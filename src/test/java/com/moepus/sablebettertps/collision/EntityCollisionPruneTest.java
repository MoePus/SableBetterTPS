package com.moepus.sablebettertps.collision;

import com.moepus.sablebettertps.rapier.RapierRuntimeTest;
import com.moepus.sablebettertps.rapier.ScratchPool;
import com.moepus.sablebettertps.storage.HoldingFixture;
import com.moepus.sablebettertps.storage.WovenClasses;
import dev.ryanhcode.sable.ActiveSableCompanion;
import dev.ryanhcode.sable.api.math.LevelReusedVectors;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.entity_collision.SubLevelEntityCollision;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot;
import dev.ryanhcode.sable.util.LevelAccelerator;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Quaterniond;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.TypeInsnNode;

import static org.junit.jupiter.api.Assertions.*;

class EntityCollisionPruneTest {
    @Test
    void preservesModpackCallSitesAndZeroVarargsAllocation(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "verifyBytecode", dir);
    }

    @Test
    void prunesAirOnlyShipsAndRetainsTrackingCustomFenceAndColliding(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "verifyTrajectoryPruning", dir);
    }

    @Test
    void matchesBetweenClosedOrderAcrossServerClientExtremeCoordsAndNestedPool(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "verifySparseCollectionAndWorkspace", dir);
    }

    static void verifyBytecode(Path dir) throws Exception {
        var node = WovenClasses.bytecode(SubLevelEntityCollision.class);
        // Sable 2.0.6 uses Math.min(II)I while 2.0.7 uses Math.clamp(JII)I for substep clamping
        boolean hasSubstepClamp = hasCallInPrefix(node, "collide", Math.class, "clamp", "(JII)I")
                || hasCallInPrefix(node, "collide", Math.class, "min", "(II)I");
        assertTrue(hasSubstepClamp, "collide* -> Math.clamp(JII)I or Math.min(II)I");
        assertCallInPrefix(node, "collide", ActiveSableCompanion.class, "getVehicleSubLevel",
                "(Lnet/minecraft/world/entity/Entity;)Ldev/ryanhcode/sable/sublevel/SubLevel;");
        assertCallInPrefix(node, "collide", LevelAccelerator.class, "getBlockState",
                "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;");
        assertCallInPrefix(node, "collide", SubLevelEntityCollision.class, "getSubLevelEntityCollisionShape",
                "(Lnet/minecraft/world/entity/Entity;Lorg/joml/Vector3dc;Ldev/ryanhcode/sable/companion/math/Pose3dc;"
                        + "Lnet/minecraft/world/level/block/state/BlockState;Ldev/ryanhcode/sable/util/LevelAccelerator;"
                        + "Lnet/minecraft/core/BlockPos;Ldev/ryanhcode/sable/api/math/LevelReusedVectors;)"
                        + "Lnet/minecraft/world/phys/shapes/VoxelShape;");

        var wrapper = node.methods.stream()
                .filter(m -> m.name.contains("sablebettertps$collectNonAirBlocks"))
                .findFirst()
                .orElseThrow();
        boolean allocatesObjectArray = Arrays.stream(wrapper.instructions.toArray())
                .anyMatch(i -> i instanceof TypeInsnNode t && t.getOpcode() == Opcodes.ANEWARRAY
                        && "java/lang/Object".equals(t.desc));
        assertFalse(allocatesObjectArray, "WrapOperation handler must not allocate Object[] varargs");

        var syntheticAllocs = node.methods.stream()
                .filter(m -> m.name.startsWith("collide"))
                .flatMap(m -> Arrays.stream(m.instructions.toArray()))
                .filter(i -> i instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW
                        && (t.desc.contains("CallbackInfo") || t.desc.contains("LocalRef")))
                .map(i -> ((TypeInsnNode) i).desc)
                .toList();
        assertEquals(List.of(), syntheticAllocs,
                "Woven collide must not allocate CallbackInfoReturnable or MixinExtras LocalRef");
    }

    private static boolean hasCallInPrefix(
            org.objectweb.asm.tree.ClassNode node, String prefix, Class<?> owner, String name, String desc) {
        return node.methods.stream()
                .filter(m -> m.name.startsWith(prefix))
                .flatMap(m -> Arrays.stream(m.instructions.toArray()))
                .anyMatch(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode c
                        && c.owner.equals(org.objectweb.asm.Type.getInternalName(owner))
                        && c.name.equals(name) && c.desc.equals(desc));
    }

    private static void assertCallInPrefix(
            org.objectweb.asm.tree.ClassNode node, String prefix, Class<?> owner, String name, String desc) {
        assertTrue(hasCallInPrefix(node, prefix, owner, name, desc), prefix + "* -> " + name + desc);
    }

    static void verifyTrajectoryPruning(Path dir) throws Exception {
        var sink = new LevelReusedVectors();
        var access = (CollisionScratchAccess) sink;
        var stack = access.sablebettertps$frameStack();
        // Entity skimming at y = 65.2..67.0 above a 1.5-tall fence placed at y = 64
        sink.fullContextBounds.set(10.0, 65.2, 10.0, 11.0, 67.0, 11.0);

        var serverLevel = mockLevel(false, -64, 320);
        var airShip = mockShip(serverLevel, 0, 0, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);
        var distantSolidShip = mockShip(serverLevel, 0, 0, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(25, 64, 25, 30, 70, 30));
        var collidingShip = mockShip(serverLevel, 0, 0, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(0, 60, 0, 31, 80, 31));
        putBlock(collidingShip, 12, 66, 11, Blocks.STONE.defaultBlockState(), false);

        var fenceBelowShip = mockShip(serverLevel, 0, 1, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(0, 60, 0, 31, 80, 95));
        Pose3d fencePose = new Pose3d();
        fencePose.position().set(0.0, 0.0, -64.0);
        HoldingFixture.set(SubLevel.class, fenceBelowShip, "lastPose", fencePose);
        HoldingFixture.set(SubLevel.class, fenceBelowShip, "pose", new Pose3d(fencePose));
        putBlock(fenceBelowShip, 10, 64, 74, Blocks.OAK_FENCE.defaultBlockState(), false);

        var trackingAirShip = mockShip(serverLevel, 1, 0, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);

        var enormePoseA = new Pose3d();
        var enormePoseB = new Pose3d();
        enormePoseB.position().set(1000.0, 1000.0, 1000.0);
        var enormousShip = mockShip(serverLevel, 2, 0, 2, enormePoseA, enormePoseB, BoundingBox3i.EMPTY);

        // 1. When customOrientation != null, nothing is recorded as verified-empty
        stack.enterScope();
        stack.setCustomOrientation(new Quaterniond());
        var setWithCustom = new ObjectOpenHashSet<SubLevel>(List.of(airShip, distantSolidShip, collidingShip));
        SubLevelVoxelScan.recordEmptySubLevels(sink, stack, setWithCustom);
        assertEquals(3, setWithCustom.size());
        assertFalse(stack.isVerifiedEmpty(airShip, 0, 10, 64, 10, 11, 67, 11));
        stack.exitScope();

        // 2. Normal entity: keeps all candidates in `intersecting` (preserving substep fma & pose updates)
        //    while marking only airShip & distantSolidShip as verified-empty!
        stack.enterScope();
        stack.setTrackingSubLevel(trackingAirShip);
        var candidates = new ObjectOpenHashSet<SubLevel>(
                List.of(airShip, distantSolidShip, collidingShip, fenceBelowShip, trackingAirShip, enormousShip));
        SubLevelVoxelScan.recordEmptySubLevels(sink, stack, candidates);
        assertEquals(6, candidates.size(), "Candidate set membership must remain intact for substep side effects");

        assertTrue(stack.isVerifiedEmpty(airShip, 0, 10, 64, 10, 11, 67, 11));
        assertTrue(stack.isVerifiedEmpty(distantSolidShip, 0, 10, 64, 10, 11, 67, 11));
        assertFalse(stack.isVerifiedEmpty(collidingShip, 0, 10, 64, 10, 11, 67, 11));
        assertFalse(stack.isVerifiedEmpty(fenceBelowShip, 0, 10, 64, 74, 11, 67, 75),
                "Must not mark sub-level with 1.5-tall fence at floor(minY) - 1 as empty");
        assertFalse(stack.isVerifiedEmpty(trackingAirShip, 0, 10, 64, 10, 11, 67, 11));
        assertFalse(stack.isVerifiedEmpty(enormousShip, 0, 10, 64, 10, 11, 67, 11));

        stack.setActiveSubLevel(airShip);
        assertFalse(SubLevelVoxelScan.resolveSubstepBlocks(
                new BlockPos(10, 64, 10), new BlockPos(11, 67, 11), stack).iterator().hasNext());

        // 3. Plot mutation after Stage 1 invalidates the empty window so newly placed stone is visited!
        airShip.getPlot().setBoundingBox(new BoundingBox3i(10, 65, 10, 10, 65, 10));
        putBlock(airShip, 10, 65, 10, Blocks.STONE.defaultBlockState(), false);
        airShip.getPlot().onBlockChange(new BlockPos(10, 65, 10), Blocks.STONE.defaultBlockState());
        assertEquals(List.of("10,65,10"), drain(SubLevelVoxelScan.resolveSubstepBlocks(
                new BlockPos(10, 64, 10), new BlockPos(11, 67, 11), stack)));
        stack.exitScope();

        // 4. Verify Integer.MIN_VALUE / Integer.MAX_VALUE bounds and inverted boxes never wrap around
        assertFalse(SubLevelVoxelScan.hasAnyNonAir(
                collidingShip, Integer.MAX_VALUE, 60, 0, Integer.MIN_VALUE, 80, 31));
        sink.fullContextBounds.set((double) Integer.MIN_VALUE, 65.0, 10.0, (double) Integer.MIN_VALUE + 1.0, 66.0, 11.0);
        var minEdgeShip = mockShip(serverLevel, 3, 0, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);
        stack.enterScope();
        var minEdgeSet = new ObjectOpenHashSet<SubLevel>(List.of(minEdgeShip));
        SubLevelVoxelScan.recordEmptySubLevels(sink, stack, minEdgeSet);
        assertEquals(1, minEdgeSet.size());
        assertTrue(stack.isVerifiedEmpty(minEdgeShip, 0, Integer.MIN_VALUE, 64, 10, Integer.MIN_VALUE + 1, 67, 11));
        stack.exitScope();

        // 4b. Verify threshold >= 16 identity index on 100 empty candidates across 10 substeps
        stack.enterScope();
        var hundredShips = new ArrayList<SubLevel>(100);
        var hundredSet = new ObjectOpenHashSet<SubLevel>(128);
        sink.fullContextBounds.set(10.0, 65.2, 10.0, 11.0, 67.0, 11.0);
        for (int s = 0; s < 100; s++) {
            var emptyCand = mockShip(serverLevel, 10 + s, 0, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);
            hundredShips.add(emptyCand);
            hundredSet.add(emptyCand);
        }
        SubLevelVoxelScan.recordEmptySubLevels(sink, stack, hundredSet);
        for (int substep = 0; substep < 10; substep++) {
            for (int s = 0; s < 100; s++) {
                assertTrue(stack.isVerifiedEmpty(hundredShips.get(s), 0, 10, 65, 10, 11, 67, 11));
            }
            assertFalse(stack.isVerifiedEmpty(collidingShip, 0, 10, 65, 10, 11, 67, 11));
        }
        hundredShips.get(57).getPlot().onBlockChange(new BlockPos(10, 65, 10), Blocks.STONE.defaultBlockState());
        assertFalse(stack.isVerifiedEmpty(hundredShips.get(57), 1, 10, 65, 10, 11, 67, 11));
        assertTrue(stack.isVerifiedEmpty(hundredShips.get(58), 0, 10, 65, 10, 11, 67, 11));
        stack.exitScope();

        // 5. End-to-end SubLevelEntityCollision.collide with a 20-degree hollow candidate preserves
        //    10-substep fma x == 0.9999999999999999, non-null empty firstCollisions, and 20-degree subLevelPose yaw
        var yawPose = new Pose3d();
        yawPose.orientation().rotateY(Math.toRadians(20.0));
        var hollowYawShip = mockShip(serverLevel, 4, 0, 2, new Pose3d(yawPose), new Pose3d(yawPose),
                new BoundingBox3i(256, 60, 0, 260, 80, 4));
        serverLevel.intersecting = List.of(hollowYawShip);
        var entity = HoldingFixture.bare(MockEntity.class);
        HoldingFixture.set(net.minecraft.world.entity.Entity.class, entity, "level", serverLevel);
        HoldingFixture.set(net.minecraft.world.entity.Entity.class, entity, "eyeHeight", 1.62f);
        entity.rawPos = new net.minecraft.world.phys.Vec3(10.3, 65.2, 10.3);
        entity.setBoundingBox(new net.minecraft.world.phys.AABB(10.0, 65.2, 10.0, 10.6, 67.0, 10.6));
        var liveSink = new LevelReusedVectors();
        var info = SubLevelEntityCollision.collide(
                entity,
                new net.minecraft.world.phys.Vec3(1.0, 0.0, 0.0),
                net.minecraft.world.phys.Vec3.ZERO,
                liveSink);
        assertNotNull(info.firstCollisions, "Empty candidate must still initialize firstCollisions map");
        assertTrue(info.firstCollisions.isEmpty());
        assertEquals(0.9999999999999999, info.motion.x, 0.0,
                "Ten fma(0.1, 1.0) substeps must preserve exact IEEE-754 x displacement");
        assertEquals(SubLevelEntityCollision.getHitBoxYaw(yawPose),
                SubLevelEntityCollision.getHitBoxYaw(liveSink.subLevelPose), 1e-12,
                "Empty candidate must still update subLevelPose orientation for subsequent yaw calculation");
    }

    static void verifySparseCollectionAndWorkspace(Path dir) throws Exception {
        // Multi-level re-entrancy warmup & zero-allocation reuse check on both LevelReusedVectors and ScratchPool
        var sink = new LevelReusedVectors();
        var access = (CollisionScratchAccess) sink;
        access.sablebettertps$enterScope();
        SparseBlockPositions outer0 = access.sablebettertps$currentPositions();
        access.sablebettertps$enterScope();
        SparseBlockPositions mid0 = access.sablebettertps$currentPositions();
        access.sablebettertps$enterScope();
        SparseBlockPositions inner0 = access.sablebettertps$currentPositions();
        assertNotSame(outer0, mid0);
        assertNotSame(outer0, inner0);
        assertNotSame(mid0, inner0);
        access.sablebettertps$exitScope();
        access.sablebettertps$exitScope();
        access.sablebettertps$exitScope();

        for (int cycle = 0; cycle < 4; cycle++) {
            access.sablebettertps$enterScope();
            access.sablebettertps$setActiveSubLevel(HoldingFixture.bare(ServerSubLevel.class));
            SubLevel outerSub = access.sablebettertps$activeSubLevel();
            SparseBlockPositions o = access.sablebettertps$currentPositions();
            access.sablebettertps$enterScope();
            access.sablebettertps$setActiveSubLevel(HoldingFixture.bare(ServerSubLevel.class));
            SubLevel midSub = access.sablebettertps$activeSubLevel();
            SparseBlockPositions m = access.sablebettertps$currentPositions();
            access.sablebettertps$enterScope();
            SparseBlockPositions i = access.sablebettertps$currentPositions();
            assertNull(access.sablebettertps$activeSubLevel());
            assertSame(outer0, o);
            assertSame(mid0, m);
            assertSame(inner0, i);
            access.sablebettertps$exitScope();
            assertSame(midSub, access.sablebettertps$activeSubLevel());
            access.sablebettertps$exitScope();
            assertSame(outerSub, access.sablebettertps$activeSubLevel());
            access.sablebettertps$exitScope();
        }

        // Verify woven @MethodScope balances scope depth even if collide throws an exception
        access.sablebettertps$enterScope();
        assertSame(outer0, access.sablebettertps$currentPositions());
        assertThrows(NullPointerException.class,
                () -> SubLevelEntityCollision.collide(null, null, null, sink));
        assertSame(outer0, access.sablebettertps$currentPositions(),
                "MethodScope finally handler must restore outer scope depth after exception");
        access.sablebettertps$exitScope();

        var allocations = new AtomicInteger();
        var pool = new ScratchPool<>(4, () -> {
            allocations.incrementAndGet();
            return new int[16];
        });
        int[] p0 = pool.acquire();
        int[] p1 = pool.acquire();
        assertEquals(2, allocations.get());
        pool.release(p1);
        pool.release(p1); // duplicate release must be ignored
        pool.release(p0);
        pool.release(p0); // duplicate release must be ignored
        for (int cycle = 0; cycle < 5; cycle++) {
            int[] a = pool.acquire();
            int[] b = pool.acquire();
            assertNotSame(a, b, "Duplicate release must never duplicate pooled reference");
            pool.release(b);
            pool.release(a);
        }
        assertEquals(2, allocations.get(), "Warm multi-slot pool must allocate zero instances on nested re-entrancy");

        // Foreign thread accessing the same LevelReusedVectors must use an isolated stack without disturbing owner
        access.sablebettertps$enterScope();
        SubLevel ownerMarker = HoldingFixture.bare(ServerSubLevel.class);
        access.sablebettertps$setActiveSubLevel(ownerMarker);
        Thread foreign = new Thread(() -> {
            access.sablebettertps$enterScope();
            assertNull(access.sablebettertps$activeSubLevel());
            access.sablebettertps$setActiveSubLevel(HoldingFixture.bare(ServerSubLevel.class));
            assertNotSame(ownerMarker, access.sablebettertps$activeSubLevel());
            access.sablebettertps$exitScope();
        });
        foreign.start();
        foreign.join();
        assertSame(ownerMarker, access.sablebettertps$activeSubLevel());
        access.sablebettertps$exitScope();

        // 1. Server-side multi-chunk negative coordinate equivalence against BlockPos.betweenClosed
        var serverLevel = mockLevel(false, -64, 320);
        var serverShip = mockShip(serverLevel, -1, -1, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(-40, -25, -40, -10, -5, -10));
        Map<String, BlockState> world = new HashMap<>();
        int[][] blocks = {
                {-33, -17, -33}, {-32, -16, -32}, {-31, -16, -32}, {-17, -15, -18}, {-16, -15, -16}
        };
        for (int[] b : blocks) {
            putBlock(serverShip, b[0], b[1], b[2], Blocks.STONE.defaultBlockState(), false);
            world.put(b[0] + "," + b[1] + "," + b[2], Blocks.STONE.defaultBlockState());
        }

        var from = new BlockPos(-14, -4, -14);
        var to = new BlockPos(-36, -20, -35);
        List<String> expected = new ArrayList<>();
        for (BlockPos p : BlockPos.betweenClosed(from, to)) {
            if (world.containsKey(p.getX() + "," + p.getY() + "," + p.getZ())) {
                expected.add(p.getX() + "," + p.getY() + "," + p.getZ());
            }
        }
        assertEquals(blocks.length, expected.size());

        access.sablebettertps$enterScope();
        SparseBlockPositions firstTake = access.sablebettertps$currentPositions();
        access.sablebettertps$enterScope();
        SparseBlockPositions nestedTake = access.sablebettertps$currentPositions();
        List<String> actualServer = drain(SubLevelVoxelScan.collectNonAir(from, to, serverShip, firstTake));
        assertEquals(expected, actualServer);

        assertEquals(expected, drain(firstTake));
        // Overlapping iterators on the same SparseBlockPositions must maintain independent cursor progress
        var iterA = firstTake.iterator();
        assertTrue(iterA.hasNext());
        BlockPos a0 = iterA.next().immutable();
        var iterB = firstTake.iterator();
        assertEquals(expected, drain(() -> iterB));
        var restA = new ArrayList<String>();
        restA.add(a0.getX() + "," + a0.getY() + "," + a0.getZ());
        while (iterA.hasNext()) {
            BlockPos p = iterA.next();
            restA.add(p.getX() + "," + p.getY() + "," + p.getZ());
        }
        assertEquals(expected, restA, "Concurrent iterator creation must not reset an in-flight cursor");

        var exhausted = firstTake.iterator();
        while (exhausted.hasNext()) exhausted.next();
        assertThrows(NoSuchElementException.class, exhausted::next);

        // Live plot mutation after collectNonAir falls back to BlockPos.betweenClosed on subsequent iteration
        var emptyWindow = SubLevelVoxelScan.collectNonAir(
                new BlockPos(0, 0, 0), new BlockPos(0, 0, 0), serverShip, firstTake);
        assertFalse(emptyWindow.iterator().hasNext());
        serverShip.getPlot().onBlockChange(new BlockPos(0, 0, 0), Blocks.STONE.defaultBlockState());
        assertEquals(List.of("0,0,0"), drain(emptyWindow));

        // Mid-iteration block mutation: visiting cell A mutates later cell B from air to stone -> active cursor visits B!
        var midMutShip = mockShip(serverLevel, 6, 0, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(384, 64, 0, 386, 64, 0));
        putBlock(midMutShip, 384, 64, 0, Blocks.STONE.defaultBlockState(), false);
        var midWindow = SubLevelVoxelScan.collectNonAir(
                new BlockPos(384, 64, 0), new BlockPos(388, 64, 0), midMutShip, firstTake);
        var midIter = midWindow.iterator();
        assertTrue(midIter.hasNext());
        BlockPos firstCell = midIter.next().immutable();
        assertEquals(new BlockPos(384, 64, 0), firstCell);
        // Mutate later cell (387, 64, 0) mid-loop after firstCell was already emitted!
        midMutShip.getPlot().setBoundingBox(new BoundingBox3i(384, 64, 0, 388, 64, 0));
        putBlock(midMutShip, 387, 64, 0, Blocks.STONE.defaultBlockState(), false);
        midMutShip.getPlot().onBlockChange(new BlockPos(387, 64, 0), Blocks.STONE.defaultBlockState());
        var seenAfterMut = new ArrayList<String>();
        while (midIter.hasNext()) {
            BlockPos p = midIter.next();
            seenAfterMut.add(p.getX() + "," + p.getY() + "," + p.getZ());
        }
        assertEquals(List.of("385,64,0", "386,64,0", "387,64,0", "388,64,0"), seenAfterMut,
                "Active cursor must switch to betweenClosed continuation from successor of last emitted block");

        // Dense 8x8x8 solid window switches early to direct clamped iteration without materializing 512 coordinate triples
        var denseShip = mockShip(serverLevel, 7, 0, 2, new Pose3d(), new Pose3d(),
                new BoundingBox3i(448, 64, 0, 455, 71, 7));
        for (int dz = 0; dz < 8; dz++)
            for (int dy = 0; dy < 8; dy++)
                for (int dx = 0; dx < 8; dx++)
                    putBlock(denseShip, 448 + dx, 64 + dy, dz, Blocks.STONE.defaultBlockState(), false);
        var denseWindow = SubLevelVoxelScan.collectNonAir(
                new BlockPos(448, 64, 0), new BlockPos(455, 71, 7), denseShip, firstTake);
        assertSame(firstTake, denseWindow);
        assertTrue(firstTake.isDirectClamped(), "Dense 8x8x8 solid window must switch to direct clamped iteration");
        assertEquals(0, firstTake.size(), "Direct clamped iteration must not retain buffered coordinate array entries");
        List<String> expectedDense = drain(BlockPos.betweenClosed(new BlockPos(448, 64, 0), new BlockPos(455, 71, 7)));
        assertEquals(expectedDense, drain(denseWindow));

        // 2. Client-side SubLevel where plot.getBoundingBox() is EMPTY and holder.getBoundingBox() is null
        var clientLevel = mockLevel(true, -64, 320);
        var clientShip = mockShip(clientLevel, -1, -1, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);
        for (int[] b : blocks) {
            putBlock(clientShip, b[0], b[1], b[2], Blocks.STONE.defaultBlockState(), true);
        }
        List<String> actualClient = drain(SubLevelVoxelScan.collectNonAir(from, to, clientShip, nestedTake));
        assertEquals(expected, actualClient);

        // 3. Extreme 32-bit coordinates beyond BlockPos.asLong's 26-bit X/Z and 12-bit Y limits
        var tallLevel = mockLevel(true, -4096, 4096);
        int farPlotX = 2_600_000 >> 2;
        var farShip = mockShip(tallLevel, farPlotX, 0, 2, new Pose3d(), new Pose3d(), BoundingBox3i.EMPTY);
        int farX = (farPlotX << 6) + 5;
        int farY = 2500;
        int farZ = 12;
        putBlock(farShip, farX, farY, farZ, Blocks.STONE.defaultBlockState(), true);
        var farIter = SubLevelVoxelScan.collectNonAir(
                new BlockPos(farX - 1, farY - 1, farZ - 1),
                new BlockPos(farX + 1, farY + 1, farZ + 1),
                farShip,
                nestedTake).iterator();
        assertTrue(farIter.hasNext());
        BlockPos hit = farIter.next();
        assertEquals(farX, hit.getX());
        assertEquals(farY, hit.getY());
        assertEquals(farZ, hit.getZ());
        assertFalse(farIter.hasNext());

        // 4. Single-cell closed-interval scan at Integer.MAX_VALUE must terminate without 32-bit wraparound
        var maxPos = new BlockPos(0, 0, Integer.MAX_VALUE);
        assertFalse(SubLevelVoxelScan.collectNonAir(maxPos, maxPos, farShip, nestedTake).iterator().hasNext());
        var maxCorner = new BlockPos(Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
        assertFalse(SubLevelVoxelScan.collectNonAir(maxCorner, maxCorner, farShip, nestedTake).iterator().hasNext());

        access.sablebettertps$exitScope();
        access.sablebettertps$exitScope();
    }

    private static List<String> drain(Iterable<BlockPos> iterable) {
        var list = new ArrayList<String>();
        for (BlockPos p : iterable) {
            list.add(p.getX() + "," + p.getY() + "," + p.getZ());
        }
        return list;
    }

    private static TestLevel mockLevel(boolean clientSide, int minY, int maxY) throws Exception {
        var level = HoldingFixture.bare(TestLevel.class);
        level.minY = minY;
        level.maxY = maxY;
        HoldingFixture.set(net.minecraft.world.level.Level.class, level, "isClientSide", clientSide);
        return level;
    }

    private static ServerSubLevel mockShip(
            net.minecraft.world.level.Level level,
            int plotX,
            int plotZ,
            int logSize,
            Pose3d lastPose,
            Pose3d logicalPose,
            BoundingBox3ic plotBox) throws Exception {
        var ship = HoldingFixture.bare(ServerSubLevel.class);
        HoldingFixture.set(SubLevel.class, ship, "level", level);
        HoldingFixture.set(SubLevel.class, ship, "lastPose", lastPose);
        HoldingFixture.set(SubLevel.class, ship, "pose", logicalPose);

        var plot = HoldingFixture.bare(ServerLevelPlot.class);
        HoldingFixture.set(LevelPlot.class, plot, "plotPos", new ChunkPos(plotX, plotZ));
        HoldingFixture.set(LevelPlot.class, plot, "logSize", logSize);
        int side = 1 << logSize;
        HoldingFixture.set(LevelPlot.class, plot, "chunks", new PlotChunkHolder[side * side]);
        HoldingFixture.set(LevelPlot.class, plot, "loadedChunks", new ArrayList<>());
        HoldingFixture.set(LevelPlot.class, plot, "blockEntityActors",
                new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>());
        HoldingFixture.set(LevelPlot.class, plot, "blockEntityReactionWheels",
                new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>());
        HoldingFixture.set(ServerLevelPlot.class, plot, "liftProviders",
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>());
        HoldingFixture.set(LevelPlot.class, plot, "subLevel", ship);
        if (plotBox != BoundingBox3i.EMPTY) {
            HoldingFixture.set(LevelPlot.class, plot, "localBounds", new BoundingBox3i(plotBox));
        }
        HoldingFixture.set(SubLevel.class, ship, "plot", plot);
        return ship;
    }

    private static void putBlock(SubLevel ship, int wx, int wy, int wz, BlockState state, boolean clientNullBounds)
            throws Exception {
        LevelPlot plot = ship.getPlot();
        int cx = wx >> 4;
        int cz = wz >> 4;
        var chunksField = LevelPlot.class.getDeclaredField("chunks");
        chunksField.setAccessible(true);
        var chunks = (PlotChunkHolder[]) chunksField.get(plot);
        var logField = LevelPlot.class.getDeclaredField("logSize");
        logField.setAccessible(true);
        int logSize = logField.getInt(plot);
        int lxChunk = cx - (plot.plotPos.x << logSize);
        int lzChunk = cz - (plot.plotPos.z << logSize);
        int idx = (lzChunk << logSize) | lxChunk;

        MockHolder holder = (MockHolder) chunks[idx];
        if (holder == null) {
            holder = HoldingFixture.bare(MockHolder.class);
            var chunk = HoldingFixture.bare(MockChunk.class);
            chunk.minSec = ship.getLevel().getMinBuildHeight() >> 4;
            int maxSec = (ship.getLevel().getMaxBuildHeight() - 1) >> 4;
            chunk.secs = new LevelChunkSection[maxSec - chunk.minSec + 1];
            holder.chunk = chunk;
            chunks[idx] = holder;
        }
        var chunk = (MockChunk) holder.chunk;
        int secIdx = (wy >> 4) - chunk.minSec;
        MockSection sec = (MockSection) chunk.secs[secIdx];
        if (sec == null) {
            sec = HoldingFixture.bare(MockSection.class);
            sec.cells = new HashMap<>();
            chunk.secs[secIdx] = sec;
        }
        int lx = wx & 15;
        int ly = wy & 15;
        int lz = wz & 15;
        sec.cells.put((ly << 8) | (lz << 4) | lx, state);
        if (!clientNullBounds) {
            if (holder.box == null) {
                holder.box = new BoundingBox3i(lx, wy, lz, lx, wy, lz);
            } else {
                holder.box.expandTo(lx, wy, lz);
            }
        }
    }

    static final class TestLevel extends net.minecraft.server.level.ServerLevel
            implements dev.ryanhcode.sable.mixinterface.plot.SubLevelContainerHolder {
        int minY;
        int maxY;
        List<SubLevel> intersecting = List.of();
        private dev.ryanhcode.sable.api.sublevel.SubLevelContainer queryContainer;

        private TestLevel() {
            super(null, null, null, null, null, null, null, false, 0, List.of(), false, null);
        }

        @Override
        public dev.ryanhcode.sable.api.sublevel.SubLevelContainer sable$getPlotContainer() {
            if (queryContainer == null) {
                queryContainer = new dev.ryanhcode.sable.api.sublevel.SubLevelContainer(this, 2, 7, 0, 0) {
                    @Override
                    protected SubLevel createSubLevel(int x, int z, Pose3d pose, java.util.UUID id) {
                        return null;
                    }

                    @Override
                    public List<? extends SubLevel> getAllSubLevels() {
                        return intersecting;
                    }

                    @Override
                    public Iterable<SubLevel> queryIntersecting(dev.ryanhcode.sable.companion.math.BoundingBox3dc bounds) {
                        return intersecting;
                    }
                };
            }
            return queryContainer;
        }

        @Override
        public int getMinBuildHeight() {
            return minY;
        }

        @Override
        public int getMaxBuildHeight() {
            return maxY;
        }

        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }
    }

    static final class MockEntity extends net.minecraft.world.entity.Entity
            implements dev.ryanhcode.sable.mixinterface.entity.entity_sublevel_collision.EntityMovementExtension,
                    dev.ryanhcode.sable.mixinterface.EntityExtension {
        net.minecraft.world.phys.Vec3 rawPos = net.minecraft.world.phys.Vec3.ZERO;
        SubLevel tracking;

        private MockEntity() {
            super(null, null);
        }

        @Override
        protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder builder) {}

        @Override
        protected void readAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}

        @Override
        protected void addAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}

        @Override
        public net.minecraft.world.phys.Vec3 position() {
            return rawPos;
        }

        @Override
        public SubLevelEntityCollision.CollisionInfo sable$getCollisionInfo() {
            return null;
        }

        @Override
        public SubLevel sable$getTrackingSubLevel() {
            return tracking;
        }

        @Override
        public void sable$setTrackingSubLevel(SubLevel subLevel) {
            this.tracking = subLevel;
        }

        @Override
        public java.util.UUID sable$getLastTrackingSubLevelID() {
            return null;
        }

        @Override
        public void sable$setLastTrackingSubLevelID(java.util.UUID uuid) {}

        @Override
        public void sable$setPosField(net.minecraft.world.phys.Vec3 vec3) {
            this.rawPos = vec3;
        }

        @Override
        public BlockPos sable$getInBlockStatePos() {
            return BlockPos.ZERO;
        }

        @Override
        public void sable$setPosSuperRaw(net.minecraft.world.phys.Vec3 pos) {
            this.rawPos = pos;
        }

        @Override
        public net.minecraft.world.phys.Vec3 sable$vanillaCollide(net.minecraft.world.phys.Vec3 vec3) {
            return vec3;
        }
    }

    static final class MockHolder extends PlotChunkHolder {
        LevelChunk chunk;
        BoundingBox3i box;

        private MockHolder() {
            super(null, null, null, null, null, null);
        }

        @Override
        public LevelChunk getChunk() {
            return chunk;
        }

        @Override
        public BoundingBox3ic getBoundingBox() {
            return box;
        }
    }

    static final class MockChunk extends LevelChunk {
        int minSec;
        LevelChunkSection[] secs;

        private MockChunk() {
            super(null, null);
        }

        @Override
        public int getMinSection() {
            return minSec;
        }

        @Override
        public LevelChunkSection[] getSections() {
            return secs;
        }
    }

    static final class MockSection extends LevelChunkSection {
        Map<Integer, BlockState> cells;

        private MockSection() {
            super(null, null);
        }

        @Override
        public boolean hasOnlyAir() {
            return cells == null || cells.isEmpty();
        }

        @Override
        public BlockState getBlockState(int x, int y, int z) {
            BlockState s = cells.get((y << 8) | (z << 4) | x);
            return s != null ? s : Blocks.AIR.defaultBlockState();
        }
    }
}

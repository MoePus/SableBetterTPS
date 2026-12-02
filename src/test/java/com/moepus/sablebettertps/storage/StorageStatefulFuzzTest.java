package com.moepus.sablebettertps.storage;

import com.moepus.sablebettertps.config.ConfigManager;
import com.moepus.sablebettertps.config.SableBetterTpsConfig;
import com.moepus.sablebettertps.storage.SubLevelFootprintTicketTracker.Footprint;
import dev.ryanhcode.sable.SableConfig;
import dev.ryanhcode.sable.SableServerConfig;
import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
import dev.ryanhcode.sable.api.physics.PhysicsPipeline;
import dev.ryanhcode.sable.api.sublevel.*;
import dev.ryanhcode.sable.companion.math.*;
import dev.ryanhcode.sable.sublevel.*;
import dev.ryanhcode.sable.sublevel.plot.*;
import dev.ryanhcode.sable.sublevel.storage.*;
import dev.ryanhcode.sable.sublevel.storage.holding.*;
import dev.ryanhcode.sable.sublevel.storage.serialization.*;
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem;
import dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager;
import dev.ryanhcode.sable.util.SableNBTUtils;
import it.unimi.dsi.fastutil.longs.*;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.*;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.*;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("deprecation")
class StorageStatefulFuzzTest {
    private static final int SEEDS = 16;
    private static final int STEPS_PER_SEED = 300;
    private static final int TICKET_CAP = 12;
    private static final int FAULT_REGION_X = 2;
    private static final int FAULT_REGION_Z = -1;
    private static final ChunkPos CORRUPT_SLOT_CHUNK = new ChunkPos(-58, -28);
    private static final byte[] INCOMPRESSIBLE_TEMPLATE = new byte[1_060_000];
    static {
        new Random(0x5AB1E206L).nextBytes(INCOMPRESSIBLE_TEMPLATE);
    }

    private static final TicketType<ChunkPos> WORLD_TICKET =
            TicketType.create("fuzz_world", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<ChunkPos> PLAYER_TICKET =
            TicketType.create("fuzz_player", Comparator.comparingLong(ChunkPos::toLong));

    @Test void matchesReferenceOracleAcrossRandomSchedulesAndFaults(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "fuzz", dir);
    }

    static void fuzz(Path dir) throws Exception {
        var pruning = SableServerConfig.SUB_LEVEL_STORAGE_PRUNING;
        var playerUnload = SableConfig.SUB_LEVELS_WITH_PLAYERS_CANNOT_UNLOAD;
        HoldingFixture.set(ModConfigSpec.ConfigValue.class, pruning, "cachedValue", true);
        HoldingFixture.set(ModConfigSpec.ConfigValue.class, playerUnload, "cachedValue", false);
        HoldingFixture.set(ConfigManager.class, null, "active",
                new SableBetterTpsConfig(true, true, true, true, true, TICKET_CAP));
        try {
            for (int seed = 0; seed < SEEDS; seed++) {
                runSeed(dir.resolve("seed-" + seed), seed);
            }
        } finally {
            HoldingFixture.set(ConfigManager.class, null, "active", null);
            playerUnload.clearCache();
            pruning.clearCache();
        }
    }

    private enum SizeKind { SMALL, LARGE_PREPARED, LARGE_EXTERNAL }

    private static final class ShipModel {
        final UUID id;
        final int plotX, plotZ;
        SizeKind sizeKind;
        int memoryVersion;
        ChunkPos memoryChunk;
        Footprint footprint;
        boolean inMemory;
        Integer diskVersion;
        ChunkPos diskChunk;
        SizeKind diskSizeKind;
        GlobalSavedSubLevelPointer lastKnownPointer;
        boolean deleted;
        boolean retiredOnDisk;
        boolean deleteSynced;

        ShipModel(UUID id, int plotX, int plotZ, SizeKind sizeKind, ChunkPos chunk, Footprint footprint) {
            this.id = id;
            this.plotX = plotX;
            this.plotZ = plotZ;
            this.sizeKind = sizeKind;
            this.memoryVersion = 1;
            this.memoryChunk = chunk;
            this.footprint = footprint;
            this.inMemory = true;
        }
    }

    private static final class Oracle {
        final Map<UUID, ShipModel> ships = new LinkedHashMap<>();
        final LongSet worldLoaded = new LongOpenHashSet();
        final Set<Long> unhealedDanglingChunks = new HashSet<>();
        ChunkPos playerPos = new ChunkPos(-16, -16);
        int simDistance = 3;
        boolean faultRegionCorrupt;
        byte[] faultRegionBackup;
        boolean corruptSlotActive;
        int nextPlot;

        boolean inFaultRegion(ChunkPos pos) {
            return pos.getRegionX() == FAULT_REGION_X && pos.getRegionZ() == FAULT_REGION_Z;
        }

        boolean isHealthyShip(ShipModel m) {
            if (!faultRegionCorrupt) return true;
            return !inFaultRegion(m.memoryChunk) && (m.diskChunk == null || !inFaultRegion(m.diskChunk));
        }
    }

    private static void runSeed(Path dir, int seed) throws Exception {
        Files.createDirectories(dir);
        var rng = new Random(0x9E3779B97F4A7C15L ^ (seed * 0xBF58476D1CE4E5B9L));
        var oracle = new Oracle();
        for (int x = -18; x <= -14; x++) {
            for (int z = -18; z <= -14; z++) oracle.worldLoaded.add(ChunkPos.asLong(x, z));
        }
        var env = new Env(dir, oracle);
        try {
            for (int step = 0; step < STEPS_PER_SEED; step++) {
                int op = rng.nextInt(100);
                if (op < 19) opCreateShip(env, oracle, rng);
                else if (op < 38) opMutateShip(env, oracle, rng);
                else if (op < 52) opMigrateShip(env, oracle, rng);
                else if (op < 63) opDeleteShip(env, oracle, rng);
                else if (op < 76) opToggleChunkLoad(env, oracle, rng);
                else if (op < 86) opMovePlayerAndSimDistance(env, oracle, rng);
                else if (op < 93) opAttachDependencies(env, oracle, rng);
                else if (op < 96) opSteadyStateTickCheck(env, oracle);
                else {
                    switch ((step + seed) % 6) {
                        case 0 -> env = opInjectDanglingPointer(env, oracle, rng);
                        case 1 -> env = opInjectOrRepairCorruptSlot(env, oracle, rng);
                        case 2 -> env = opToggleFaultRegionTruncation(env, oracle, rng);
                        case 3 -> opSaveWithInjectedException(env, oracle, rng);
                        case 4 -> opSaveAll(env, oracle, rng.nextBoolean());
                        default -> env = opRestart(env, oracle, rng);
                    }
                }

                assertInvariants(env, oracle, "seed=" + seed + " step=" + step + " op=" + op);
                for (var checkM : oracle.ships.values()) {
                    if (!checkM.deleted && oracle.isHealthyShip(checkM) && checkM.diskVersion == null
                            && env.container.getSubLevel(checkM.id) == null && !env.allHolding.containsKey(checkM.id)) {
                        fail("Unsaved ship vanished immediately at seed=" + seed + " step=" + step + " op=" + op
                                + " id=" + checkM.id + " memChunk=" + checkM.memoryChunk + " fp=" + checkM.footprint);
                    }
                }
            }
            // Final clean convergence check: repair injected faults, sync save, reopen, and verify full state.
            if (oracle.faultRegionCorrupt) env = repairFaultRegion(env, oracle);
            if (oracle.corruptSlotActive) env = clearCorruptSlot(env, oracle);
            env.storage.throwUncheckedOnWrite = false;
            opSaveAll(env, oracle, false);
            assertSteadyZeroReads(env, oracle);
            env = reopenClean(env, oracle);
            assertCommittedMatchesOracle(env, oracle, "seed=" + seed + " final");
        } finally {
            env.closeQuietly();
        }
    }

    private static ChunkPos randomHealthyChunk(Random rng) {
        return switch (rng.nextInt(3)) {
            case 0 -> new ChunkPos(-24 + rng.nextInt(18), -24 + rng.nextInt(18)); // region (-1, -1)
            case 1 -> new ChunkPos(4 + rng.nextInt(20), -24 + rng.nextInt(18));   // region (0, -1)
            default -> new ChunkPos(-54 + rng.nextInt(16), -24 + rng.nextInt(18)); // region (-2, -1)
        };
    }

    private static Footprint chooseFootprint(Oracle oracle, ChunkPos origin, Random rng) {
        int kind = rng.nextInt(6);
        if (kind <= 3) {
            int w = rng.nextInt(3), h = rng.nextInt(3); // area 1..9 <= cap (12)
            return new Footprint(origin.x, origin.z, origin.x + w, origin.z + h);
        }
        if (kind == 4) {
            // Oversized (5x4 = 20 > cap=12) anchored near player so player covers >= 8 chunks -> overhang <= 12 (promotable).
            int px = oracle.playerPos.x - 1, pz = oracle.playerPos.z - 1;
            if (px >= -28 && px <= 20 && pz >= -28 && pz <= -6) {
                return new Footprint(px, pz, px + 4, pz + 3);
            }
        }
        // Oversized (5x4 = 20 > cap=12) far from player -> overhang > 12 (unpromotable until player approaches).
        return new Footprint(origin.x, origin.z, origin.x + 4, origin.z + 3);
    }

    private static void opCreateShip(Env env, Oracle oracle, Random rng) throws Exception {
        long activeCount = oracle.ships.values().stream().filter(m -> !m.deleted).count();
        if (activeCount >= 28 || oracle.nextPlot >= 960) return;
        ChunkPos chunk = rng.nextInt(12) == 0
                ? new ChunkPos(FAULT_REGION_X * 32 + 2 + rng.nextInt(6), FAULT_REGION_Z * 32 + 4 + rng.nextInt(6))
                : randomHealthyChunk(rng);
        Footprint fp = inFaultRegionStatic(chunk)
                ? new Footprint(chunk.x, chunk.z, chunk.x + 1, chunk.z + 1)
                : chooseFootprint(oracle, chunk, rng);
        ChunkPos origin = new ChunkPos(fp.minX(), fp.minZ());
        SizeKind size = switch (rng.nextInt(24)) {
            case 0 -> SizeKind.LARGE_EXTERNAL;
            case 1, 2, 3, 4, 5 -> SizeKind.LARGE_PREPARED;
            default -> SizeKind.SMALL;
        };
        int slot = oracle.nextPlot++;
        int plotX = slot & 31, plotZ = slot >> 5;
        UUID id = new UUID(0xCAFE000000000000L | env.seedTag, slot + 1L);
        var model = new ShipModel(id, plotX, plotZ, size, origin, fp);
        oracle.ships.put(id, model);

        if (rng.nextBoolean() && !oracle.inFaultRegion(origin)) {
            var ship = allocateLiveShip(env, model, List.of());
            assertNotNull(ship);
        } else {
            var hChunk = env.fixture.chunk(origin, true);
            hChunk.markKeepLoaded();
            var data = buildSubLevelData(model, List.of());
            hChunk.acceptHoldingSubLevel(new HoldingSubLevel(data, null));
            env.dirtyChunks.add(origin.toLong());
        }
    }

    private static void opMutateShip(Env env, Oracle oracle, Random rng) {
        var candidates = inMemoryShips(env, oracle);
        if (candidates.isEmpty()) return;
        var model = candidates.get(rng.nextInt(candidates.size()));
        model.memoryVersion++;
        if (rng.nextInt(6) == 0) {
            model.sizeKind = model.sizeKind == SizeKind.SMALL ? SizeKind.LARGE_PREPARED : SizeKind.SMALL;
        }
        var live = (FuzzShip) env.container.getSubLevel(model.id);
        if (live != null) {
            live.setUserDataTag(buildUserData(model));
        } else {
            var held = env.allHolding.get(model.id);
            assertNotNull(held);
            var pos = held.data().getOriginLoadedChunk();
            var updated = buildSubLevelData(model, held.data().dependencies());
            var hChunk = env.loadedHoldingChunks.get(pos.toLong());
            hChunk.acceptHoldingSubLevel(new HoldingSubLevel(updated, held.pointer()));
            env.dirtyChunks.add(pos.toLong());
        }
    }

    private static void opMigrateShip(Env env, Oracle oracle, Random rng) throws Exception {
        var candidates = inMemoryShips(env, oracle).stream().filter(oracle::isHealthyShip).toList();
        if (candidates.isEmpty()) return;
        var model = candidates.get(rng.nextInt(candidates.size()));
        ChunkPos nextOrigin = randomHealthyChunk(rng);
        int w = model.footprint.maxX() - model.footprint.minX();
        int h = model.footprint.maxZ() - model.footprint.minZ();
        Footprint nextFp = new Footprint(nextOrigin.x, nextOrigin.z, nextOrigin.x + w, nextOrigin.z + h);
        model.memoryVersion++;
        model.memoryChunk = nextOrigin;
        model.footprint = nextFp;

        var live = (FuzzShip) env.container.getSubLevel(model.id);
        if (live != null) {
            applyPoseAndBounds(live, model);
        } else {
            var held = env.allHolding.get(model.id);
            assertNotNull(held);
            var oldPos = held.data().getOriginLoadedChunk();
            var dest = env.fixture.chunk(nextOrigin, true);
            dest.markKeepLoaded();
            var updated = buildSubLevelData(model, held.data().dependencies());
            dest.acceptHoldingSubLevel(new HoldingSubLevel(updated, held.pointer()));
            env.dirtyChunks.add(nextOrigin.toLong());
            if (oldPos != null) env.dirtyChunks.add(oldPos.toLong());
        }
    }

    private static void opDeleteShip(Env env, Oracle oracle, Random rng) throws Exception {
        var candidates = inMemoryShips(env, oracle);
        if (candidates.isEmpty()) return;
        var model = candidates.get(rng.nextInt(candidates.size()));
        var live = (ServerSubLevel) env.container.getSubLevel(model.id);
        GlobalSavedSubLevelPointer ptr;
        if (live != null) {
            ptr = live.getLastSerializationPointer();
            live.markRemoved();
            env.container.removeSubLevel(live, SubLevelRemovalReason.REMOVED);
        } else {
            var held = env.allHolding.get(model.id);
            assertNotNull(held);
            ptr = held.pointer();
            var shell = HoldingFixture.bare(ServerSubLevel.class);
            shell.setUniqueId(model.id);
            shell.setLastSerializationPointer(ptr);
            shell.markRemoved();
            assertDoesNotThrow(() -> env.fixture.map.queueDeletion(shell));
        }
        model.deleted = true;
        model.inMemory = false;
        if (ptr != null) {
            model.lastKnownPointer = ptr;
            model.retiredOnDisk = true;
        } else if (model.diskVersion == null) {
            model.deleteSynced = true;
        }
    }

    private static void opToggleChunkLoad(Env env, Oracle oracle, Random rng) {
        ChunkPos target;
        var active = oracle.ships.values().stream().filter(m -> !m.deleted).toList();
        if (!active.isEmpty() && rng.nextBoolean()) {
            var m = active.get(rng.nextInt(active.size()));
            target = m.memoryChunk;
        } else {
            target = randomHealthyChunk(rng);
        }
        long key = target.toLong();
        boolean load = !oracle.worldLoaded.contains(key);
        env.setWorldChunkLoaded(target, load);
        if (!load) {
            for (var sub : List.copyOf(env.container.getAllSubLevels())) {
                var fp = Footprint.of(sub.boundingBox());
                if (target.x >= fp.minX() && target.x <= fp.maxX() && target.z >= fp.minZ() && target.z <= fp.maxZ()) {
                    assertDoesNotThrow(() -> env.fixture.map.moveToUnloaded((ServerSubLevel) sub, target));
                    var m = oracle.ships.get(sub.getUniqueId());
                    if (m != null && env.allHolding.containsKey(m.id)) {
                        m.memoryChunk = env.allHolding.get(m.id).data().getOriginLoadedChunk();
                    }
                }
            }
        }
        env.advanceTick(1);
        assertDoesNotThrow(env.fixture::tickHoldingChunks);
        syncLocationsFromEngine(env, oracle);
    }

    private static void opMovePlayerAndSimDistance(Env env, Oracle oracle, Random rng) {
        var active = oracle.ships.values().stream().filter(m -> !m.deleted && oracle.isHealthyShip(m)).toList();
        ChunkPos nextPos = !active.isEmpty() && rng.nextBoolean()
                ? active.get(rng.nextInt(active.size())).memoryChunk
                : randomHealthyChunk(rng);
        int nextDist = 2 + rng.nextInt(4); // 2..5
        env.updatePlayer(nextPos, nextDist);
        env.advanceTick(1 + rng.nextInt(6));
        assertDoesNotThrow(env.fixture::tickHoldingChunks);
        env.flushDistanceUpdates();
        env.advanceTick(1);
        assertDoesNotThrow(env.fixture::tickHoldingChunks);
        syncLocationsFromEngine(env, oracle);
    }

    private static void opAttachDependencies(Env env, Oracle oracle, Random rng) {
        var heldList = new ArrayList<>(env.allHolding.values());
        if (heldList.isEmpty()) return;
        var root = heldList.get(rng.nextInt(heldList.size()));
        var model = oracle.ships.get(root.data().uuid());
        if (model == null || model.deleted) return;
        var deps = new ArrayList<UUID>();
        // Include a nonexistent stale UUID to exercise stale dependency pruning.
        deps.add(new UUID(0xDEAD000000000000L, rng.nextLong()));
        // Optionally include a real ship (holding or on disk in another chunk/region) without creating a self-loop.
        var others = oracle.ships.values().stream()
                .filter(m -> !m.deleted && !m.id.equals(model.id) && oracle.isHealthyShip(m))
                .toList();
        if (!others.isEmpty() && rng.nextBoolean()) {
            deps.add(others.get(rng.nextInt(others.size())).id);
        }
        model.memoryVersion++;
        var pos = root.data().getOriginLoadedChunk();
        var updated = buildSubLevelData(model, deps);
        env.loadedHoldingChunks.get(pos.toLong()).acceptHoldingSubLevel(new HoldingSubLevel(updated, root.pointer()));
        env.dirtyChunks.add(pos.toLong());
    }

    private static void opSteadyStateTickCheck(Env env, Oracle oracle) {
        assertSteadyZeroReads(env, oracle);
    }

    private static void assertSteadyZeroReads(Env env, Oracle oracle) {
        env.flushDistanceUpdates();
        // Drain any pending status queue first, then verify a pure steady-state tick performs zero payload reads.
        env.advanceTick(1);
        assertDoesNotThrow(env.fixture::tickHoldingChunks);
        syncLocationsFromEngine(env, oracle);
        if (!oracle.corruptSlotActive && !oracle.faultRegionCorrupt) {
            int before = env.storage.payloadReads.get();
            env.advanceTick(1);
            assertDoesNotThrow(env.fixture::tickHoldingChunks);
            syncLocationsFromEngine(env, oracle);
            assertEquals(before, env.storage.payloadReads.get(), "Unexpected repeated payload reads on steady-state tick");
        }
    }

    private static Env opInjectDanglingPointer(Env env, Oracle oracle, Random rng) throws Exception {
        opSaveAll(env, oracle, false);
        ChunkPos pos = randomHealthyChunk(rng);
        env.closeClean();
        var orphan = new SavedSubLevelPointer((short) 6, (short) (700 + rng.nextInt(200)));
        var key = new SectorFileStore.Key(pos, -1);
        int slot = pos.getRegionLocalX() | pos.getRegionLocalZ() << 5;
        try (var store = new SectorFileStore(env.dir, key, true)) {
            var existing = store.read(slot);
            int[] prior = existing == null ? new int[0] : existing.getIntArray("pointers");
            int[] combined = Arrays.copyOf(prior, prior.length + 1);
            combined[prior.length] = orphan.packed();
            var tag = new CompoundTag();
            tag.putIntArray("pointers", combined);
            store.write(Map.of(slot, tag));
        }
        // Also drop a residual .tx_deleted.* marker targeting an absent/pruned shard to test constructor drain.
        var absentPtr = new GlobalSavedSubLevelPointer(pos, (short) 11, (short) 15);
        Files.write(env.dir.resolve(".tx_deleted." + UUID.randomUUID() + "." + pos.toLong() + "." + absentPtr.local().packed()),
                new byte[0]);
        oracle.unhealedDanglingChunks.add(pos.toLong());

        var reopened = new Env(env.dir, oracle, env.seedTag);
        reopened.setWorldChunkLoaded(pos, true);
        reopened.advanceTick(1);
        assertDoesNotThrow(reopened.fixture::tickHoldingChunks);
        syncLocationsFromEngine(reopened, oracle);
        int readsAfterHydrate = reopened.storage.payloadReads.get();
        for (int i = 0; i < 3; i++) {
            reopened.advanceTick(1);
            assertDoesNotThrow(reopened.fixture::tickHoldingChunks);
            syncLocationsFromEngine(reopened, oracle);
        }
        if (!oracle.corruptSlotActive && !oracle.faultRegionCorrupt) {
            assertEquals(readsAfterHydrate, reopened.storage.payloadReads.get(),
                    "Dangling pointer must heal on first lookup without per-tick retries");
        }
        return reopened;
    }

    private static Env opInjectOrRepairCorruptSlot(Env env, Oracle oracle, Random rng) throws Exception {
        if (oracle.corruptSlotActive) {
            return clearCorruptSlot(env, oracle);
        }
        opSaveAll(env, oracle, false);
        env.closeClean();
        var shardKey = new SectorFileStore.Key(CORRUPT_SLOT_CHUNK, 8);
        var dummy = new CompoundTag();
        dummy.putUUID("uuid", UUID.randomUUID());
        try (var file = new SectorFileStore(env.dir, shardKey, true)) {
            file.write(Map.of(0, dummy));
            SectorFileStore.writeFully(file.channel, ByteBuffer.wrap(new byte[]{99}), file.offset(file.span(0)) + 4);
        }
        var regionKey = new SectorFileStore.Key(CORRUPT_SLOT_CHUNK, -1);
        int indexSlot = CORRUPT_SLOT_CHUNK.getRegionLocalX() | CORRUPT_SLOT_CHUNK.getRegionLocalZ() << 5;
        try (var region = new SectorFileStore(env.dir, regionKey, true)) {
            var idx = new CompoundTag();
            idx.putIntArray("pointers", new int[]{new SavedSubLevelPointer((short) 8, (short) 0).packed()});
            region.write(Map.of(indexSlot, idx));
        }
        oracle.corruptSlotActive = true;
        var reopened = new Env(env.dir, oracle, env.seedTag);
        reopened.setWorldChunkLoaded(CORRUPT_SLOT_CHUNK, true);
        reopened.advanceTick(1);
        assertDoesNotThrow(reopened.fixture::tickHoldingChunks); // attempt 1 -> delay 0
        reopened.advanceTick(1);
        assertDoesNotThrow(reopened.fixture::tickHoldingChunks); // attempt 2 -> delay 20
        int beforeBackoffTick = reopened.storage.payloadReads.get();
        reopened.advanceTick(1);
        assertDoesNotThrow(reopened.fixture::tickHoldingChunks); // suppressed by backoff
        assertEquals(beforeBackoffTick, reopened.storage.payloadReads.get(), "Corrupt slot must honor exponential backoff");
        syncLocationsFromEngine(reopened, oracle);
        return reopened;
    }

    private static Env clearCorruptSlot(Env env, Oracle oracle) throws Exception {
        opSaveAll(env, oracle, false);
        env.closeClean();
        Files.deleteIfExists(new SectorFileStore.Key(CORRUPT_SLOT_CHUNK, 8).path(env.dir));
        var regionKey = new SectorFileStore.Key(CORRUPT_SLOT_CHUNK, -1);
        if (Files.exists(regionKey.path(env.dir))) {
            int indexSlot = CORRUPT_SLOT_CHUNK.getRegionLocalX() | CORRUPT_SLOT_CHUNK.getRegionLocalZ() << 5;
            try (var region = new SectorFileStore(env.dir, regionKey, false)) {
                region.write(Collections.singletonMap(indexSlot, null));
            }
        }
        oracle.worldLoaded.remove(CORRUPT_SLOT_CHUNK.toLong());
        oracle.corruptSlotActive = false;
        return new Env(env.dir, oracle, env.seedTag);
    }

    private static Env opToggleFaultRegionTruncation(Env env, Oracle oracle, Random rng) throws Exception {
        if (oracle.faultRegionCorrupt) {
            return repairFaultRegion(env, oracle);
        }
        opSaveAll(env, oracle, false);
        env.closeClean();
        Path faultPath = env.dir.resolve("r." + FAULT_REGION_X + "." + FAULT_REGION_Z + ".slvlr");
        oracle.faultRegionBackup = Files.exists(faultPath) ? Files.readAllBytes(faultPath) : null;
        Files.write(faultPath, new byte[]{7, 7, 7});
        oracle.faultRegionCorrupt = true;
        return new Env(env.dir, oracle, env.seedTag);
    }

    private static Env repairFaultRegion(Env env, Oracle oracle) throws Exception {
        // Commit all healthy regions while the fault region is still truncated, then repair and reconcile.
        opSaveAll(env, oracle, false);
        env.closeClean();
        Path faultPath = env.dir.resolve("r." + FAULT_REGION_X + "." + FAULT_REGION_Z + ".slvlr");
        if (oracle.faultRegionBackup != null) Files.write(faultPath, oracle.faultRegionBackup);
        else Files.deleteIfExists(faultPath);
        oracle.faultRegionBackup = null;
        oracle.faultRegionCorrupt = false;
        oracle.ships.values().removeIf(m -> oracle.inFaultRegion(m.memoryChunk) && m.diskVersion == null && !m.deleted);
        for (var m : oracle.ships.values()) {
            boolean touchedFault = oracle.inFaultRegion(m.memoryChunk)
                    || (m.diskChunk != null && oracle.inFaultRegion(m.diskChunk));
            if (!touchedFault) continue;
            if (m.deleted && m.diskVersion != null && !m.deleteSynced) {
                // Pending .tx_deleted.* marker on the repaired region will drain when Env reopens below.
                if (m.retiredOnDisk) m.deleteSynced = true;
                else m.deleted = false;
            }
            if (!m.deleted && m.diskVersion != null) {
                m.memoryVersion = m.diskVersion;
                m.memoryChunk = m.diskChunk;
                m.sizeKind = m.diskSizeKind;
                m.inMemory = false;
            }
        }
        return new Env(env.dir, oracle, env.seedTag);
    }

    private static void opSaveWithInjectedException(Env env, Oracle oracle, Random rng) {
        env.storage.throwUncheckedOnWrite = true;
        try {
            assertDoesNotThrow(env.fixture.map::saveAll);
        } finally {
            env.storage.throwUncheckedOnWrite = false;
        }
        syncLocationsFromEngine(env, oracle);
    }

    private static void opSaveAll(Env env, Oracle oracle, boolean async) throws Exception {
        syncLocationsFromEngine(env, oracle);
        var liveTargetChunks = new HashMap<UUID, ChunkPos>();
        var visitedLive = new HashSet<ServerSubLevel>();
        for (var rootSub : List.copyOf(env.container.getAllSubLevels())) {
            var root = (ServerSubLevel) rootSub;
            if (visitedLive.contains(root) || root.isRemoved()) continue;
            var chain = dev.ryanhcode.sable.api.SubLevelHelper.getLoadingDependencyChain(root);
            var p = root.logicalPose().position();
            var pos = new ChunkPos(BlockPos.containing(p.x, p.y, p.z));
            for (var member : chain) {
                if (!member.isRemoved() && visitedLive.add(member)) {
                    liveTargetChunks.put(member.getUniqueId(), pos);
                }
            }
        }
        for (var m : oracle.ships.values()) {
            if (m.deleted || !oracle.isHealthyShip(m)) continue;
            var live = (ServerSubLevel) env.container.getSubLevel(m.id);
            var held = env.allHolding.get(m.id);
            if (live != null) {
                m.memoryChunk = liveTargetChunks.getOrDefault(m.id, m.memoryChunk);
                m.inMemory = true;
            } else if (held != null) {
                m.memoryChunk = held.data().getOriginLoadedChunk();
                m.inMemory = true;
            } else {
                assertNotNull(m.diskVersion, "Unsaved ship vanished from memory before saveAll: " + m.id);
                m.inMemory = false;
            }
        }
        if (async) {
            var prev = AsyncSaveScope.enter(true);
            try {
                assertDoesNotThrow(env.fixture.map::saveAll);
            } finally {
                AsyncSaveScope.exit(prev);
            }
            assertDoesNotThrow(env.storage::flush);
        } else {
            assertDoesNotThrow(env.fixture.map::saveAll);
        }

        for (var m : oracle.ships.values()) {
            if (!oracle.isHealthyShip(m)) continue;
            if (m.deleted) {
                m.deleteSynced = true;
                continue;
            }
            if (m.inMemory) {
                m.diskVersion = m.memoryVersion;
                m.diskChunk = m.memoryChunk;
                m.diskSizeKind = m.sizeKind;
            }
            var live = (ServerSubLevel) env.container.getSubLevel(m.id);
            var held = env.allHolding.get(m.id);
            if (live != null) m.lastKnownPointer = live.getLastSerializationPointer();
            else if (held != null) m.lastKnownPointer = held.pointer();
            m.inMemory = live != null || held != null;
        }
        oracle.unhealedDanglingChunks.removeIf(env.loadedHoldingChunks::containsKey);
        assertCommittedMatchesOracle(env, oracle, async ? "async-saveAll" : "sync-saveAll");
    }

    private static Env opRestart(Env env, Oracle oracle, Random rng) throws Exception {
        if (rng.nextBoolean()) {
            opSaveAll(env, oracle, false);
            return reopenClean(env, oracle);
        }
        // Simulated crash restart: discard unsaved in-memory edits and optionally plant an uncommitted journal image.
        env.closeWithoutMapSave();
        if (rng.nextBoolean()) {
            var scratchKey = new SectorFileStore.Key(-2, -1, 12);
            var before = RollbackJournal.capture(env.dir, scratchKey, Map.of(0, new CompoundTag()));
            RollbackJournal.begin(env.dir, List.of(before));
            try (var torn = new SectorFileStore(env.dir, scratchKey, true)) {
                var dirty = new CompoundTag();
                dirty.putInt("torn", 1);
                torn.write(Map.of(0, dirty));
            }
        }
        oracle.ships.values().removeIf(m -> !m.deleted && m.diskVersion == null);
        for (var m : oracle.ships.values()) {
            if (m.deleted) {
                if (m.retiredOnDisk && oracle.isHealthyShip(m)) m.deleteSynced = true;
                else if (m.diskVersion != null && !m.retiredOnDisk) {
                    m.deleted = false;
                }
            }
            if (!m.deleted && m.diskVersion != null && oracle.isHealthyShip(m)) {
                m.memoryVersion = m.diskVersion;
                m.memoryChunk = m.diskChunk;
                m.sizeKind = m.diskSizeKind;
                m.inMemory = false;
            }
        }
        var reopened = new Env(env.dir, oracle, env.seedTag);
        assertCommittedMatchesOracle(reopened, oracle, "crash-restart");
        return reopened;
    }

    private static Env reopenClean(Env env, Oracle oracle) throws Exception {
        env.closeClean();
        for (var m : oracle.ships.values()) {
            if (!m.deleted) m.inMemory = false;
            else if (m.retiredOnDisk && oracle.isHealthyShip(m)) m.deleteSynced = true;
        }
        return new Env(env.dir, oracle, env.seedTag);
    }

    private static void syncLocationsFromEngine(Env env, Oracle oracle) {
        for (var m : oracle.ships.values()) {
            if (m.deleted) continue;
            var live = (ServerSubLevel) env.container.getSubLevel(m.id);
            var held = env.allHolding.get(m.id);
            if (live != null) {
                var p = live.logicalPose().position();
                m.memoryChunk = new ChunkPos(BlockPos.containing(p.x, p.y, p.z));
                m.footprint = Footprint.of(live.boundingBox());
                m.inMemory = true;
            } else if (held != null) {
                if (held.data().getOriginLoadedChunk() != null) m.memoryChunk = held.data().getOriginLoadedChunk();
                m.footprint = Footprint.of(held.data().bounds());
                m.inMemory = true;
            } else {
                m.inMemory = false;
            }
        }
    }

    private static List<ShipModel> inMemoryShips(Env env, Oracle oracle) {
        var result = new ArrayList<ShipModel>();
        for (var m : oracle.ships.values()) {
            if (!m.deleted && (env.container.getSubLevel(m.id) != null || env.allHolding.containsKey(m.id))) {
                result.add(m);
            }
        }
        return result;
    }

    private static void assertInvariants(Env env, Oracle oracle, String context) throws Exception {
        // 1. Live and holding sets are strictly disjoint, and deleted ships never appear in either.
        var liveIds = new HashSet<UUID>();
        for (var sub : env.container.getAllSubLevels()) {
            assertTrue(liveIds.add(sub.getUniqueId()), context + ": duplicate live ship");
            var m = oracle.ships.get(sub.getUniqueId());
            assertNotNull(m, context + ": unknown live ship " + sub.getUniqueId());
            assertFalse(m.deleted, context + ": deleted ship still live " + m.id);
            assertFalse(env.allHolding.containsKey(m.id), context + ": ship simultaneously live and holding " + m.id);
        }
        for (var entry : env.allHolding.entrySet()) {
            var id = entry.getKey();
            var held = entry.getValue();
            var m = oracle.ships.get(id);
            assertNotNull(m, context + ": unknown holding ship " + id);
            assertFalse(m.deleted, context + ": deleted ship in allHoldingSubLevels " + id);
            var pos = held.data().getOriginLoadedChunk();
            assertNotNull(pos, context + ": null origin chunk on holding ship " + id);
            var chunk = env.loadedHoldingChunks.get(pos.toLong());
            assertNotNull(chunk, context + ": holding ship points to unloaded holding chunk " + id);
            assertSame(held, ((HoldingChunkAccess) chunk).sablebettertps$entries().get(id),
                    context + ": chunk entries out of sync with allHoldingSubLevels " + id);
        }
        for (var chunk : env.loadedHoldingChunks.values()) {
            for (var entry : ((HoldingChunkAccess) chunk).sablebettertps$entries().entrySet()) {
                assertSame(entry.getValue(), env.allHolding.get(entry.getKey()),
                        context + ": orphaned entry in holding chunk " + chunk.getChunkPos());
            }
        }

        // 2. HoldingMapEngine internal caches (cleanStamps & quarantined) never leak stale HoldingSubLevels.
        for (var held : env.cleanStamps().keySet()) {
            assertSame(held, env.allHolding.get(held.data().uuid()), context + ": leaked cleanStamps entry");
        }
        for (var held : env.quarantined()) {
            assertSame(held, env.allHolding.get(held.data().uuid()), context + ": leaked quarantined entry");
        }

        // 3. SubLevelFootprintTicketTracker active tickets never exceed cap, never hold empty maps or deleted ships,
        //    and match the exact derived ticket entries in ServerChunkCache.
        int expectedCacheTickets = 0;
        for (var entry : env.activeTickets().entrySet()) {
            UUID ownerId = entry.getKey();
            Long2LongOpenHashMap chunks = entry.getValue();
            assertFalse(chunks.isEmpty(), context + ": empty ticket map for " + ownerId);
            assertTrue(chunks.size() <= TICKET_CAP,
                    context + ": ticket count " + chunks.size() + " exceeded cap " + TICKET_CAP + " for " + ownerId);
            var model = oracle.ships.get(ownerId);
            if (model != null) assertFalse(model.deleted, context + ": deleted ship retained footprint tickets " + ownerId);
            expectedCacheTickets += chunks.size();
        }
        long actualSubLevelTickets = env.fixture.level.cache.tickets.stream()
                .filter(t -> t.type() == SubLevelFootprintTicketTracker.FOOTPRINT_TICKET_TYPE)
                .count();
        assertEquals(expectedCacheTickets, actualSubLevelTickets, context + ": mismatched region ticket count");
    }

    private static void assertCommittedMatchesOracle(Env env, Oracle oracle, String context) throws Exception {
        var io = (CheckedSubLevelStorage) env.storage;
        var expectedByChunk = new HashMap<ChunkPos, Map<UUID, ShipModel>>();
        for (var m : oracle.ships.values()) {
            if (!oracle.isHealthyShip(m)) continue;
            if (m.deleted) {
                if (m.deleteSynced) {
                    assertNull(env.container.getSubLevel(m.id), context + ": resurrected live ship " + m.id);
                    assertNull(env.allHolding.get(m.id), context + ": resurrected holding ship " + m.id);
                }
                continue;
            }
            if (m.diskVersion != null) {
                expectedByChunk.computeIfAbsent(m.diskChunk, k -> new HashMap<>()).put(m.id, m);
            }
        }

        // Scan every healthy region index on disk to ensure 1-to-1 correspondence with Oracle's committed ships.
        var seenOnDisk = new HashSet<UUID>();
        int[] healthyRegionXs = oracle.faultRegionCorrupt
                ? new int[]{-2, -1, 0}
                : new int[]{-2, -1, 0, FAULT_REGION_X};
        for (int rx : healthyRegionXs) {
            int rz = -1;
            var regionKey = new SectorFileStore.Key(rx, rz, -1);
            if (Files.notExists(regionKey.path(env.dir))) continue;
            for (int localZ = 0; localZ < 32; localZ++) {
                for (int localX = 0; localX < 32; localX++) {
                    var pos = new ChunkPos((rx << 5) + localX, (rz << 5) + localZ);
                    if (pos.equals(CORRUPT_SLOT_CHUNK)) continue;
                    var chunkRead = io.sablebettertps$loadHoldingChunkChecked(pos);
                    assertNotEquals(StorageReadStatus.IO_ERROR, chunkRead.status(), context + ": unreadable healthy chunk " + pos);
                    var chunkVal = chunkRead.value();
                    if (chunkVal == null) continue;
                    for (var localPtr : chunkVal.getSubLevelPointers()) {
                        var subRead = io.sablebettertps$loadSubLevelChecked(pos, localPtr);
                        if (subRead.status() == StorageReadStatus.ABSENT && oracle.unhealedDanglingChunks.contains(pos.toLong())) {
                            continue;
                        }
                        assertEquals(StorageReadStatus.PRESENT, subRead.status(),
                                context + ": broken pointer " + localPtr + " in healthy chunk " + pos);
                        var data = subRead.value();
                        assertNotNull(data);
                        UUID id = data.uuid();
                        assertTrue(seenOnDisk.add(id), context + ": duplicate committed ship across indices " + id);
                        var expectedInChunk = expectedByChunk.getOrDefault(pos, Map.of());
                        var model = expectedInChunk.get(id);
                        assertNotNull(model, () -> {
                            var actualModel = oracle.ships.get(id);
                            return context + ": unexpected or misplaced ship " + id + " in " + pos
                                    + " (oracle model=" + (actualModel == null ? "null"
                                    : "deleted=" + actualModel.deleted + ",deleteSynced=" + actualModel.deleteSynced
                                    + ",diskChunk=" + actualModel.diskChunk + ",memChunk=" + actualModel.memoryChunk
                                    + ",diskVer=" + actualModel.diskVersion + ",memVer=" + actualModel.memoryVersion
                                    + ",live=" + (env.container.getSubLevel(id) != null)
                                    + ",held=" + env.allHolding.containsKey(id)) + ")";
                        });
                        CompoundTag user = data.fullTag().getCompound("user_data");
                        assertEquals(model.diskVersion.intValue(), user.getInt("version"),
                                context + ": stale NBT version for " + id);
                        verifyCargo(user, model.diskSizeKind, model.diskVersion, context);
                    }
                }
            }
        }
        int expectedTotal = expectedByChunk.values().stream().mapToInt(Map::size).sum();
        assertEquals(expectedTotal, seenOnDisk.size(), context + ": committed ship count mismatch against Oracle");
    }

    private static boolean inFaultRegionStatic(ChunkPos pos) {
        return pos.getRegionX() == FAULT_REGION_X && pos.getRegionZ() == FAULT_REGION_Z;
    }

    private static BoundingBox3d boundsForFootprint(Footprint fp) {
        return new BoundingBox3d((fp.minX() << 4) + 4, 60, (fp.minZ() << 4) + 4,
                (fp.maxX() << 4) + 12, 68, (fp.maxZ() << 4) + 12);
    }

    private static Pose3d poseForChunk(ChunkPos chunk) {
        var pose = new Pose3d();
        pose.position().set(chunk.getMinBlockX() + 8.5, 64.5, chunk.getMinBlockZ() + 8.5);
        pose.rotationPoint().set(0.5, 0.5, 0.5);
        return pose;
    }

    private static CompoundTag buildUserData(ShipModel m) {
        var user = new CompoundTag();
        user.putInt("version", m.memoryVersion);
        user.putInt("fpMinX", m.footprint.minX());
        user.putInt("fpMinZ", m.footprint.minZ());
        user.putInt("fpMaxX", m.footprint.maxX());
        user.putInt("fpMaxZ", m.footprint.maxZ());
        if (m.sizeKind == SizeKind.LARGE_PREPARED) {
            byte[] cargo = new byte[270_000];
            Arrays.fill(cargo, (byte) (m.memoryVersion & 0x7F));
            ByteBuffer.wrap(cargo).putInt(0, m.memoryVersion);
            user.putByteArray("cargo", cargo);
        } else if (m.sizeKind == SizeKind.LARGE_EXTERNAL) {
            byte[] cargo = INCOMPRESSIBLE_TEMPLATE.clone();
            ByteBuffer.wrap(cargo).putInt(0, m.memoryVersion);
            user.putByteArray("cargo", cargo);
        }
        return user;
    }

    private static void verifyCargo(CompoundTag user, SizeKind kind, int version, String context) {
        if (kind == SizeKind.SMALL) {
            assertFalse(user.contains("cargo"), context + ": unexpected cargo on small ship");
            return;
        }
        byte[] cargo = user.getByteArray("cargo");
        assertEquals(kind == SizeKind.LARGE_PREPARED ? 270_000 : INCOMPRESSIBLE_TEMPLATE.length, cargo.length, context);
        assertEquals(version, ByteBuffer.wrap(cargo).getInt(0), context + ": corrupt cargo stamp");
    }

    private static SubLevelData buildSubLevelData(ShipModel m, List<UUID> deps) {
        var pose = poseForChunk(m.memoryChunk);
        var bounds = boundsForFootprint(m.footprint);
        var tag = new CompoundTag();
        tag.putUUID("uuid", m.id);
        tag.put("pose", SableNBTUtils.writePose3d(pose));
        tag.put("world_bounds", SableNBTUtils.writeBoundingBox(bounds));
        var plot = new CompoundTag();
        plot.putInt("log_size", 7);
        plot.putInt("plot_x", m.plotX);
        plot.putInt("plot_z", m.plotZ);
        plot.put("chunks", new CompoundTag());
        tag.put("plot", plot);
        tag.put("user_data", buildUserData(m));
        var filtered = new ArrayList<>(deps);
        filtered.remove(m.id);
        if (!filtered.isEmpty()) SubLevelCodec.putDependencies(tag, filtered);
        var data = new SubLevelData(m.id, bounds, pose, filtered, tag);
        data.setOriginLoadedChunk(m.memoryChunk);
        return data;
    }

    private static FuzzShip allocateLiveShip(Env env, ShipModel m, List<UUID> deps) {
        var ship = (FuzzShip) env.container.allocateSubLevel(m.id, m.plotX, m.plotZ, poseForChunk(m.memoryChunk));
        applyPoseAndBounds(ship, m);
        return ship;
    }

    private static void applyPoseAndBounds(FuzzShip ship, ShipModel m) {
        ship.logicalPose().set(poseForChunk(m.memoryChunk));
        ship.setUserDataTag(buildUserData(m));
    }

    private static class FuzzStorage extends SubLevelStorage {
        final AtomicInteger payloadReads = new AtomicInteger();
        boolean throwUncheckedOnWrite;

        FuzzStorage(Path dir) { super(dir); }

        @Override public GlobalSavedSubLevelPointer attemptSaveSubLevel(ChunkPos pos, SubLevelData data) {
            if (throwUncheckedOnWrite) throw new UncheckedIOException(new IOException("Injected allocate fault"));
            return super.attemptSaveSubLevel(pos, data);
        }

        public boolean sablebettertps$saveSubLevelAtPointerChecked(GlobalSavedSubLevelPointer p, SubLevelData d) {
            if (throwUncheckedOnWrite) throw new UncheckedIOException(new IOException("Injected stage fault"));
            return ((CheckedSubLevelStorage) this).sablebettertps$coordinator().stage(p, d == null ? null : d.fullTag());
        }

        public boolean sablebettertps$stageHoldingChunk(ChunkPos pos, SubLevelHoldingChunk chunk) {
            if (throwUncheckedOnWrite) throw new UncheckedIOException(new IOException("Injected index stage fault"));
            return ((CheckedSubLevelStorage) this).sablebettertps$coordinator().stage(pos, chunk);
        }

        public StorageReadResult<SubLevelData> sablebettertps$loadSubLevelChecked(ChunkPos pos, SavedSubLevelPointer p) {
            payloadReads.incrementAndGet();
            return ((CheckedSubLevelStorage) this).sablebettertps$coordinator().load(pos, p);
        }
    }

    private static final class FuzzPlayer extends ServerPlayer {
        ChunkPos pos;
        private FuzzPlayer() { super(null, null, null, null); }
        @Override public boolean isSpectator() { return false; }
        @Override public ChunkPos chunkPosition() { return pos; }
    }

    private static final class FuzzChunkMap extends ChunkMap {
        DistanceManager dm;
        private FuzzChunkMap() { super(null, null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override public DistanceManager getDistanceManager() { return dm; }
        @Override public ChunkHolder getVisibleChunkIfPresent(long key) { return null; }
    }

    private static final class FuzzPlot extends ServerLevelPlot {
        int plotX, plotZ;
        private FuzzPlot() { super(null, 0, 0, 0, null); }
        @Override public void load(CompoundTag tag) {
            plotX = tag.getInt("plot_x");
            plotZ = tag.getInt("plot_z");
        }
        @Override public Iterable<BlockEntitySubLevelActor> getBlockEntityActors() { return List.of(); }
        @Override public BoundingBox3ic getBoundingBox() { return new BoundingBox3i(0, 0, 0, 0, 0, 0); }
        @Override public BlockPos getCenterBlock() { return BlockPos.ZERO; }
        @Override public CompoundTag save() {
            var tag = new CompoundTag();
            tag.putInt("log_size", 7);
            tag.putInt("plot_x", plotX);
            tag.putInt("plot_z", plotZ);
            tag.put("chunks", new CompoundTag());
            return tag;
        }
    }

    private static final class FuzzShip extends ServerSubLevel {
        FuzzPlot plot;
        ServerLevel world;
        BoundingBox3d bounds = new BoundingBox3d(4, 60, 4, 12, 68, 12);
        private FuzzShip() { super(null, 0, 0, null); }
        @Override public ServerLevelPlot getPlot() { return plot; }
        @Override public ServerLevel getLevel() { return world; }
        @Override public void buildMassTracker() {}
        @Override public void updateMergedMassData(float partialTick) {}
        @Override public void updateLastPose() {}
        @Override public void updateBoundingBox() {}
        @Override public void forceUpdateGlobalBounds() {}
        @Override public BoundingBox3dc boundingBox() { return bounds; }
        @Override public void setUserDataTag(CompoundTag tag) {
            super.setUserDataTag(tag);
            if (tag != null && tag.contains("fpMinX")) {
                bounds = boundsForFootprint(new Footprint(
                        tag.getInt("fpMinX"), tag.getInt("fpMinZ"), tag.getInt("fpMaxX"), tag.getInt("fpMaxZ")));
            }
        }
        @Override public void deleteAllEntities() {}
        @Override public void onRemove() {}
    }

    private static final class FuzzContainer extends ServerSubLevelContainer {
        FuzzContainer(ServerLevel level) { super(level, 5, 7, 16384, 16384); }

        @Override protected SubLevel createSubLevel(int x, int z, Pose3d pose, UUID id) {
            var ship = HoldingFixture.bare(FuzzShip.class);
            ship.world = getLevel();
            ship.plot = HoldingFixture.bare(FuzzPlot.class);
            ship.plot.plotX = x;
            ship.plot.plotZ = z;
            ship.setUniqueId(id);
            try {
                HoldingFixture.set(LevelPlot.class, ship.plot, "plotPos", new ChunkPos(x, z));
                var holder = HoldingFixture.bare(PlotChunkHolder.class);
                var chunk = HoldingFixture.bare(LevelChunk.class);
                var section = HoldingFixture.bare(LevelChunkSection.class);
                HoldingFixture.set(LevelChunkSection.class, section, "nonEmptyBlockCount", (short) 1);
                HoldingFixture.set(ChunkAccess.class, chunk, "sections", new LevelChunkSection[]{section});
                HoldingFixture.set(PlotChunkHolder.class, holder, "chunk", chunk);
                HoldingFixture.set(LevelPlot.class, ship.plot, "loadedChunks", List.of(holder));
                HoldingFixture.set(SubLevel.class, ship, "pose", new Pose3d(pose));
                HoldingFixture.set(SubLevel.class, ship, "lastPose", new Pose3d(pose));
            } catch (Exception ex) { throw new AssertionError(ex); }
            return ship;
        }
    }

    private static final class FuzzPhysics extends SubLevelPhysicsSystem {
        FuzzContainer owner;
        private FuzzPhysics() { super(null); }
        @Override public Iterable<SubLevel> queryIntersecting(BoundingBox3dc box) {
            var result = new ArrayList<SubLevel>();
            for (var sub : owner.getAllSubLevels()) {
                if (sub.boundingBox().intersects(box)) result.add(sub);
            }
            return result;
        }
        @Override public PhysicsPipeline getPipeline() {
            return (PhysicsPipeline) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PhysicsPipeline.class}, (proxy, method, args) -> null);
        }
    }

    private static final class Env {
        private static final Field ALL_HOLDING = field(SubLevelHoldingChunkMap.class, "allHoldingSubLevels");
        private static final Field LOADED_CHUNKS = field(SubLevelHoldingChunkMap.class, "loadedHoldingChunks");
        private static final Field DIRTY_CHUNKS = field(SubLevelHoldingChunkMap.class, "dirtyHoldingChunks");
        private static final Field CLEAN_STAMPS = field(HoldingMapEngine.class, "cleanStamps");
        private static final Field QUARANTINED = field(HoldingMapEngine.class, "quarantined");
        private static final Field TICKETS = field(HoldingMapEngine.class, "tickets");
        private static final Field ACTIVE_TICKETS = field(SubLevelFootprintTicketTracker.class, "active");

        final Path dir;
        final long seedTag;
        final FuzzStorage storage;
        final HoldingFixture fixture;
        final FuzzContainer container;
        final HoldingMapEngine engine;
        final DedicatedPlayerList playerList;
        final FuzzPlayer player;
        final FuzzChunkMap chunkMap;
        final Set<ChunkPos> playerTicketChunks = new HashSet<>();
        final Object2ObjectMap<UUID, HoldingSubLevel> allHolding;
        final Long2ObjectMap<SubLevelHoldingChunk> loadedHoldingChunks;
        final LongSet dirtyChunks;
        final Oracle oracle;
        boolean closed;

        Env(Path dir, Oracle oracle) throws Exception {
            this(dir, oracle, dir.getFileName().toString().hashCode() & 0xFFFFFFFFL);
        }

        @SuppressWarnings("unchecked")
        Env(Path dir, Oracle oracle, long seedTag) throws Exception {
            this.dir = dir;
            this.seedTag = seedTag;
            this.oracle = oracle;
            this.storage = new FuzzStorage(dir);
            this.fixture = new HoldingFixture(dir, storage);
            this.container = new FuzzContainer(fixture.level);
            var physics = HoldingFixture.bare(FuzzPhysics.class);
            physics.owner = container;
            container.takePhysicsSystem(physics);
            fixture.level.container = container;
            HoldingFixture.set(SubLevelHoldingChunkMap.class, fixture.map, "container", container);
            HoldingFixture.set(ServerSubLevelContainer.class, container, "holdingChunkMap", fixture.map);

            var server = HoldingFixture.bare(DedicatedServer.class);
            this.playerList = HoldingFixture.bare(DedicatedPlayerList.class);
            HoldingFixture.set(PlayerList.class, playerList, "simulationDistance", oracle.simDistance);
            server.setPlayerList(playerList);
            fixture.level.server = server;

            this.player = HoldingFixture.bare(FuzzPlayer.class);
            player.pos = oracle.playerPos;
            fixture.level.players = List.of(player);

            fixture.level.cache.distanceManager = new DistanceManager(Runnable::run, Runnable::run) {
                @Override protected boolean isChunkToRemove(long pos) { return false; }
                @Override protected ChunkHolder getChunk(long pos) { return null; }
                @Override protected ChunkHolder updateChunkScheduling(long pos, int l, ChunkHolder h, int old) { return h; }
            };
            this.chunkMap = HoldingFixture.bare(FuzzChunkMap.class);
            chunkMap.dm = fixture.level.cache.distanceManager;
            HoldingFixture.set(ServerChunkCache.class, fixture.level.cache, "chunkMap", chunkMap);

            this.engine = ((HoldingGroupAccess) fixture.map).sablebettertps$engine();
            this.allHolding = (Object2ObjectMap<UUID, HoldingSubLevel>) ALL_HOLDING.get(fixture.map);
            this.loadedHoldingChunks = (Long2ObjectMap<SubLevelHoldingChunk>) LOADED_CHUNKS.get(fixture.map);
            this.dirtyChunks = (LongSet) DIRTY_CHUNKS.get(fixture.map);

            for (long key : oracle.worldLoaded.toLongArray()) {
                var pos = new ChunkPos(key);
                fixture.level.cache.distanceManager.addRegionTicket(WORLD_TICKET, pos, 2, pos);
                fixture.map.updateChunkStatus(pos, true);
            }
            applyPlayerTickets();
            flushDistanceUpdates();
            fixture.tickHoldingChunks();
            syncLocationsFromEngine(this, oracle);
        }

        void setWorldChunkLoaded(ChunkPos pos, boolean loaded) {
            long key = pos.toLong();
            if (loaded) {
                if (oracle.worldLoaded.add(key)) {
                    fixture.level.cache.distanceManager.addRegionTicket(WORLD_TICKET, pos, 2, pos);
                }
            } else if (oracle.worldLoaded.remove(key)) {
                fixture.level.cache.distanceManager.removeRegionTicket(WORLD_TICKET, pos, 2, pos);
            }
            flushDistanceUpdates();
            fixture.map.updateChunkStatus(pos, loaded || playerTicketChunks.contains(pos));
        }

        void updatePlayer(ChunkPos nextPos, int nextSimDist) {
            oracle.playerPos = nextPos;
            oracle.simDistance = nextSimDist;
            player.pos = nextPos;
            try {
                HoldingFixture.set(PlayerList.class, playerList, "simulationDistance", nextSimDist);
            } catch (Exception ex) { throw new AssertionError(ex); }
            applyPlayerTickets();
            flushDistanceUpdates();
        }

        private void applyPlayerTickets() {
            var desired = new HashSet<ChunkPos>();
            int d = oracle.simDistance;
            for (int dx = -d + 1; dx < d; dx++) {
                for (int dz = -d + 1; dz < d; dz++) {
                    desired.add(new ChunkPos(oracle.playerPos.x + dx, oracle.playerPos.z + dz));
                }
            }
            for (var old : List.copyOf(playerTicketChunks)) {
                if (!desired.contains(old)) {
                    playerTicketChunks.remove(old);
                    fixture.level.cache.distanceManager.removeRegionTicket(PLAYER_TICKET, old, 2, old);
                    if (!oracle.worldLoaded.contains(old.toLong())) fixture.map.updateChunkStatus(old, false);
                }
            }
            for (var added : desired) {
                if (playerTicketChunks.add(added)) {
                    fixture.level.cache.distanceManager.addRegionTicket(PLAYER_TICKET, added, 2, added);
                    fixture.map.updateChunkStatus(added, true);
                }
            }
        }

        void flushDistanceUpdates() {
            fixture.level.cache.distanceManager.runAllUpdates(chunkMap);
        }

        void advanceTick(long delta) {
            fixture.level.tick += delta;
        }

        @SuppressWarnings("unchecked")
        Map<HoldingSubLevel, ?> cleanStamps() throws Exception {
            return (Map<HoldingSubLevel, ?>) CLEAN_STAMPS.get(engine);
        }

        @SuppressWarnings("unchecked")
        Set<HoldingSubLevel> quarantined() throws Exception {
            return (Set<HoldingSubLevel>) QUARANTINED.get(engine);
        }

        @SuppressWarnings("unchecked")
        Map<UUID, Long2LongOpenHashMap> activeTickets() throws Exception {
            return (Map<UUID, Long2LongOpenHashMap>) ACTIVE_TICKETS.get(TICKETS.get(engine));
        }

        void closeClean() {
            if (closed) return;
            closed = true;
            assertDoesNotThrow(() -> fixture.map.close());
            assertTrue(fixture.level.cache.tickets.stream()
                    .noneMatch(t -> t.type() == PhysicsChunkTicketManager.SUB_LEVEL_LOADED_TICKET_TYPE));
        }

        void closeWithoutMapSave() {
            if (closed) return;
            closed = true;
            try { storage.close(); } catch (IOException ignored) {}
        }

        void closeQuietly() {
            if (closed) return;
            closed = true;
            try { fixture.map.close(); } catch (Exception ignored) {}
        }

        private static Field field(Class<?> owner, String name) {
            try {
                var f = owner.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (ReflectiveOperationException ex) { throw new AssertionError(ex); }
        }
    }
}

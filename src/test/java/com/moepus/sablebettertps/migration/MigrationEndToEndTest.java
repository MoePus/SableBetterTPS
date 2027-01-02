package com.moepus.sablebettertps.migration;

import com.moepus.sablebettertps.MixinPlugin;
import com.moepus.sablebettertps.SableBetterTps;
import com.moepus.sablebettertps.api.migration.MigrationResult;
import com.moepus.sablebettertps.api.migration.MigrationStatus;
import com.moepus.sablebettertps.api.migration.PackRequest;
import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.SableStructureTags;
import com.moepus.sablebettertps.api.migration.TeleportRequest;
import com.moepus.sablebettertps.api.migration.TetherPolicy;
import com.moepus.sablebettertps.api.migration.UnpackRequest;
import com.moepus.sablebettertps.api.migration.spi.EdgeKind;
import com.moepus.sablebettertps.api.migration.spi.EdgeSink;
import com.moepus.sablebettertps.api.migration.spi.MigrationQuery;
import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.api.migration.spi.StructureConnectivityContributor;
import com.moepus.sablebettertps.api.migration.spi.StructureGroupContributor;
import com.moepus.sablebettertps.api.migration.spi.StructureMigrationContributor;
import com.moepus.sablebettertps.config.SableBetterTpsConfig;
import com.moepus.sablebettertps.migration.engine.ChunkSectionMigrator;
import com.moepus.sablebettertps.migration.engine.ConnectivityResolver;
import com.moepus.sablebettertps.migration.engine.EntityMigrationPipeline;
import com.moepus.sablebettertps.migration.engine.RapierConstraintRegistry;
import com.moepus.sablebettertps.migration.engine.StructureMigrationEngine;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData;
import com.moepus.sablebettertps.migration.vault.StructureVaultStore;
import com.moepus.sablebettertps.storage.AsyncSaveScope;
import com.moepus.sablebettertps.storage.HoldingFixture;
import com.moepus.sablebettertps.storage.CheckedSubLevelStorage;
import com.moepus.sablebettertps.storage.HoldingGroupAccess;
import com.moepus.sablebettertps.storage.StorageReadStatus;
import com.moepus.sablebettertps.storage.SubLevelStorageEngine;
import com.moepus.sablebettertps.storage.WovenClasses;
import dev.ryanhcode.sable.SableConfig;
import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
import dev.ryanhcode.sable.api.physics.PhysicsPipeline;
import dev.ryanhcode.sable.api.physics.PhysicsPipelineBody;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintHandle;
import dev.ryanhcode.sable.api.physics.mass.MassTracker;
import dev.ryanhcode.sable.api.physics.object.box.BoxHandle;
import dev.ryanhcode.sable.api.physics.object.box.BoxPhysicsObject;
import dev.ryanhcode.sable.api.physics.object.rope.RopeHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopePhysicsObject;
import dev.ryanhcode.sable.api.sublevel.KinematicContraption;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.mixinterface.plot.SubLevelContainerHolder;
import dev.ryanhcode.sable.physics.floating_block.FloatingBlockController;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot;
import dev.ryanhcode.sable.sublevel.plot.heat.SubLevelHeatMapManager;
import dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunkMap;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelStorage;
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem;
import dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests exercising the woven Sable container, physics pipeline, on-disk
 * {@code .sable} storage, vault/WAL lifecycle, and dedicated-server classloader
 * isolation.
 */
final class MigrationEndToEndTest {

    @Test
    void packAndUnpackAcrossDimensionsWithPlotDeltaAndZeroTombstones(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runPackAndUnpackE2E", dir);
    }

    @Test
    void sameDimFastPathCrossDimGroupUnloadedDeleteAndMultiWorldLifecycle(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runTeleportUnloadedDeleteAndLifecycleE2E", dir);
    }

    @Test
    void crashRecoveryStagingRollbackAndDiskPersistenceReconciliation(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runCrashRecoveryE2E", dir);
    }

    @Test
    void dedicatedServerClassloaderIsolation(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runDedicatedServerIsolationE2E", dir);
    }

    @Test
    void entitiesRidingTreeHeightmapStartTickingAndHydrationTimeout(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runEntitiesHeightmapAndTimeoutE2E", dir);
    }

    @Test
    void forbiddenBlockTagsBlockPackAndTeleportWithoutFalsePositives(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runForbiddenBlockTagsE2E", dir);
    }

    @Test
    void airOnlyChunkWithAuxLightPreservedAndAttachmentFailureAbortsMigration(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runAirOnlyChunkAuxLightAndFailureRollbackE2E", dir);
    }

    @Test
    void partialRecoveryKeepsGroupUntilAllMembersAreDurable(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runPartialRecovery", dir);
    }

    static void runPartialRecovery(Path dir) throws Exception {
        UUID archive = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID tx = UUID.randomUUID();
        var vault = StructureVaultStore.open(dirPathVault(dir));
        var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
        var members = List.of(dummyArchive(archive, first).subLevels().getFirst(),
                dummyArchive(archive, second).subLevels().getFirst());
        vault.store(new StructureArchiveCodec.StructureArchive(archive, first, System.currentTimeMillis(),
                "Group", 2, Level.OVERWORLD.location().toString(), members));
        wal.beginStaging(tx, InFlightTransferWal.Operation.UNPACK, null,
                Level.OVERWORLD.location().toString(), archive, List.of(first, second));
        assertTrue(vault.stageUnlink(archive));
        wal.markCommittedPendingFlush(tx);
        try (var env = new E2EEnvironment(dir)) {
            env.createPopulatedShip(env.overworld, first, 0, 0, 4, "Persisted",
                    new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
            env.overworld.map.saveAll();
        }
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                StructureMigrationEngine.onLevelSave(env.overworld);
                assertTrue(Files.exists(wal.walPath(tx)));
                assertTrue(Files.exists(vault.unlinkingPath(archive)));
                assertFalse(Files.exists(vault.archivePath(archive)));
                env.createPopulatedShip(env.overworld, second, 1, 0, 4, "Restored",
                        new Vector3d(164, 80, 100), new Vector3d(), new Vector3d());
                checkpoint(env.overworld, false);
                assertFalse(Files.exists(wal.walPath(tx)));
                assertFalse(Files.exists(vault.unlinkingPath(archive)));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
        checkReopened(dir.resolve("overworld"), first, new Vector3d(100, 80, 100));
        checkReopened(dir.resolve("overworld"), second, new Vector3d(164, 80, 100));
    }

    @Test
    void immediateSameDimensionUnpackSurvivesFirstCheckpointAndRetry(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runUnpackCheckpoint", dir);
    }

    @Test
    void unreadableLegacyEvidenceCannotConsumeAnArchive(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runUnreadableRecovery", dir);
    }

    static void runUnreadableRecovery(Path dir) throws Exception {
        var vault = StructureVaultStore.open(dirPathVault(dir));
        var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
        UUID tx = UUID.randomUUID(), archive = UUID.randomUUID(), id = UUID.randomUUID();
        vault.store(dummyArchive(archive, id));
        wal.beginStaging(tx, InFlightTransferWal.Operation.UNPACK, null,
                Level.OVERWORLD.location().toString(), archive, List.of(id));
        assertTrue(vault.stageUnlink(archive));
        wal.markCommittedPendingFlush(tx);
        try (var env = new E2EEnvironment(dir)) {
            Files.write(dir.resolve("overworld/r.7.8.slvlr"), new byte[]{1});
            assertEquals(StorageReadStatus.IO_ERROR, disk(env.overworld).persisted(id));
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                env.pumpTicks(21);
                assertTrue(Files.exists(wal.walPath(tx)));
                assertTrue(Files.exists(vault.unlinkingPath(archive)));
                assertFalse(Files.exists(vault.archivePath(archive)));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    @Test
    void retryDuringRollbackDoesNotInvalidateTheClaim(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runClaimRetry", dir);
    }

    static void runClaimRetry(Path dir) throws Exception {
        UUID id = UUID.randomUUID(), tx = UUID.randomUUID(), orphan = UUID.randomUUID();
        UUID archive;
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                env.createPopulatedShip(env.overworld, id, 0, 0, 4, "Claim",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                var pack = SableStructureApi.get().pack(PackRequest.of(Level.OVERWORLD, id), members -> {
                    var tag = new CompoundTag();
                    tag.putUUID("claim", id);
                    return tag;
                });
                env.pumpTicks(1);
                archive = pack.getNow(null).archiveId();
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }

        var store = StructureVaultStore.open(dirPathVault(dir));
        var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
        wal.beginStaging(tx, InFlightTransferWal.Operation.UNPACK, null,
                Level.OVERWORLD.location().toString(), archive, List.of(id));
        assertTrue(store.stageUnlink(archive));
        store.store(dummyArchive(orphan, UUID.randomUUID()));
        assertTrue(store.stageUnlink(orphan));
        var blocker = Files.createDirectory(store.archivePath(archive));
        var busy = Files.createFile(blocker.resolve("busy"));
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var api = SableStructureApi.get();
                var target = new Vector3d(164, 80, 100);
                var blocked = api.unpack(archive, data -> fail("Authorization before rollback"));
                var uncertain = api.unpack(UnpackRequest.of(orphan, Level.OVERWORLD, target));
                env.pumpTicks(2);
                assertEquals(MigrationStatus.PREFLIGHT_FAILED, blocked.getNow(null).status());
                assertEquals(MigrationStatus.PREFLIGHT_FAILED, uncertain.getNow(null).status());
                assertTrue(Files.exists(wal.walPath(tx)));
                Files.delete(busy);
                Files.delete(blocker);
                var retry = api.unpack(archive, data -> id.equals(data.getUUID("claim"))
                        ? UnpackRequest.of(archive, Level.OVERWORLD, target) : null);
                env.pumpTicks(1);
                assertEquals(MigrationStatus.SUCCESS, retry.getNow(null).status());
                assertNotNull(env.overworld.container.getSubLevel(id));
                assertFalse(Files.exists(wal.walPath(tx)));
                var replay = api.unpack(UnpackRequest.of(archive, Level.OVERWORLD, target));
                env.pumpTicks(1);
                assertEquals(MigrationStatus.ARCHIVE_NOT_FOUND, replay.getNow(null).status());
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    @Test
    void teardownFailureDoesNotSkipOtherHooksOrSourceRemoval(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runTeardownFailure", dir);
    }

    static void runTeardownFailure(Path dir) throws Exception {
        UUID id = UUID.randomUUID();
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var src = (TestContainer) env.overworld.container;
                env.createPopulatedShip(env.overworld, id, 0, 0, 4, "Callbacks",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                var first = new CleanupProbe(id, true);
                var second = new CleanupProbe(id, false);
                SableStructureApi.registerMigrationContributor(first);
                SableStructureApi.registerMigrationContributor(second);
                src.failOnce = true;
                var move = SableStructureApi.get().pack(PackRequest.of(Level.OVERWORLD, id));
                env.pumpTicks(1);
                assertEquals(MigrationStatus.SUCCESS, move.getNow(null).status());
                assertEquals(2, first.probes);
                assertEquals(1, second.removals);
                assertNull(src.getSubLevel(id));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    private static final class CleanupProbe implements StructureMigrationContributor {
        final UUID owner;
        final boolean fail;
        int probes;
        int removals;

        CleanupProbe(UUID owner, boolean fail) {
            this.owner = owner;
            this.fail = fail;
        }

        @Override public String modId() { return "cleanup_" + owner + "_" + fail; }
        @Override public boolean mayAffect(MigrationQuery query) {
            if (!owner.equals(query.subLevelId())) return false;
            if (++probes == 2 && fail) throw new IllegalStateException("Injected teardown failure");
            return true;
        }
        @Override public boolean capture(MigrationQuery query, CompoundTag data) { return false; }
        @Override public void beforeSourceRemove(MigrationQuery query) { removals++; }
        @Override public void restore(ServerLevel level, ServerSubLevel sub, PlotDelta delta, CompoundTag data) {
            fail("No contributor payload was captured");
        }
    }

    @Test
    void sourceFailureCannotReturnSuccessOrReleaseTheGate(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runSourceFailure", dir);
    }

    static void runSourceFailure(Path dir) throws Exception {
        checkSourceFailure(dir.resolve("pack"), false);
        checkSourceFailure(dir.resolve("teleport"), true);
    }

    private static void checkSourceFailure(Path dir, boolean teleport) throws Exception {
        UUID id = UUID.randomUUID();
        try (var env = new E2EEnvironment(dir)) {
            var src = (TestContainer) env.overworld.container;
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var api = SableStructureApi.get();
                var live = env.createPopulatedShip(env.overworld, id, 0, 0, 4, "Pending",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                env.overworld.map.saveAll();
                src.refuseRemoval = true;
                src.throwOnRemoval = teleport;
                var move = teleport ? api.teleport(toNether(id)) : api.pack(PackRequest.of(Level.OVERWORLD, id));
                env.pumpTicks(1);
                var result = move.getNow(null);
                assertEquals(MigrationStatus.INTERNAL_ERROR, result.status());
                assertEquals(id, result.primarySubLevelId());
                assertSame(live, src.getSubLevel(id));
                var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
                assertEquals(1, wal.scanForRecovery().toRollForward().size());
                var blocked = teleport ? api.delete(Level.NETHER, id)
                        : api.unpack(result.archiveId(), data -> fail("Pending archive must not be authorized"));
                env.pumpTicks(1);
                assertEquals(MigrationStatus.PREFLIGHT_FAILED, blocked.getNow(null).status());
                src.refuseRemoval = false;
                env.pumpTicks(20);
                assertNull(src.getSubLevel(id));
                assertTrue(wal.scanForRecovery().toRollForward().isEmpty());
                env.overworld.storage.flush();
                assertEquals(StorageReadStatus.ABSENT, disk(env.overworld).persisted(id));
                if (teleport) {
                    assertEquals(StorageReadStatus.PRESENT, disk(env.nether).persisted(id));
                } else {
                    var release = api.unpack(UnpackRequest.of(result.archiveId(), Level.OVERWORLD,
                            new Vector3d(164, 80, 100)));
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.SUCCESS, release.getNow(null).status());
                }
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    @Test
    void restartBeforeSealRetiresPersistedTargetBeforeReactivatingArchive(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runRestartBeforeSeal", dir);
    }

    static void runRestartBeforeSeal(Path dir) throws Exception {
        UUID tx = UUID.randomUUID(), archive = UUID.randomUUID(), id = UUID.randomUUID();
        var vault = StructureVaultStore.open(dirPathVault(dir));
        var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
        vault.store(dummyArchive(archive, id));
        wal.beginStaging(tx, InFlightTransferWal.Operation.UNPACK, null,
                Level.OVERWORLD.location().toString(), archive, List.of(id));
        assertTrue(vault.stageUnlink(archive));
        try (var env = new E2EEnvironment(dir)) {
            env.createPopulatedShip(env.overworld, id, 0, 0, 4, "Provisional",
                    new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
            env.overworld.map.saveAll();
            assertEquals(StorageReadStatus.PRESENT, disk(env.overworld).persisted(id));
        }
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                assertTrue(SableStructureApi.get().archivedIds().contains(archive));
                assertFalse(Files.exists(wal.walPath(tx)));
                env.overworld.storage.flush();
                assertEquals(StorageReadStatus.ABSENT, disk(env.overworld).persisted(id));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    private enum SaveCase { SYNC, ASYNC, DIRECT_FLUSH, FAILED_RETIRE, INCOMPLETE_RETIRE, FAILED_PUBLICATION }

    static void runUnpackCheckpoint(Path dir) throws Exception {
        for (var mode : SaveCase.values()) checkUnpackCheckpoint(dir.resolve(mode.name()), mode);
    }

    private static void checkUnpackCheckpoint(Path root, SaveCase mode) throws Exception {
        UUID id = UUID.randomUUID();
        var target = new Vector3d(mode == SaveCase.ASYNC ? 100 : 164, 80, 100);
        var folder = root.resolve("overworld");
        var blocker = folder.resolve(".tx_journal.tmp");
        try (var env = new E2EEnvironment(root)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var level = env.overworld;
                var old = env.createPopulatedShip(level, id, 0, 0, 4, "Checkpoint",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                level.map.saveAll();
                assertNotNull(old.getLastSerializationPointer());
                var api = SableStructureApi.get();
                var pack = api.pack(PackRequest.of(Level.OVERWORLD, id));
                env.pumpTicks(4);
                assertEquals(MigrationStatus.SUCCESS, pack.getNow(null).status());
                var archive = pack.join().archiveId();
                var vault = dirPathVault(root);
                var backup = vault.resolve(archive + ".dat.unlinking");
                var request = UnpackRequest.of(archive, Level.OVERWORLD, target);
                if (mode == SaveCase.DIRECT_FLUSH || mode == SaveCase.FAILED_PUBLICATION) level.storage.flush();
                if (mode == SaveCase.INCOMPLETE_RETIRE) {
                    var damaged = Files.write(folder.resolve("r.7.8.slvlr"), new byte[]{1});
                    var denied = api.unpack(request);
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.PREFLIGHT_FAILED, denied.getNow(null).status());
                    assertTrue(api.archivedIds().contains(archive));
                    Files.delete(damaged);
                }
                if (mode == SaveCase.FAILED_RETIRE || mode == SaveCase.FAILED_PUBLICATION) {
                    Files.createDirectory(blocker);
                    var denied = api.unpack(request);
                    env.pumpTicks(4);
                    assertEquals(mode == SaveCase.FAILED_RETIRE ? MigrationStatus.PREFLIGHT_FAILED
                            : MigrationStatus.STAGE_FAILED, denied.getNow(null).status());
                    assertTrue(Files.exists(vault.resolve(archive + ".dat")));
                    assertNull(level.container.getSubLevel(id));
                    Files.delete(blocker);
                }
                var unpack = api.unpack(request);
                env.pumpTicks(4);
                assertEquals(MigrationStatus.SUCCESS, unpack.getNow(null).status(), mode.name());
                var restored = (ServerSubLevel) level.container.getSubLevel(id);
                assertNotSame(old, restored);
                assertTrue(disk(level).durable(id, restored.getLastSerializationPointer()));
                assertFalse(Files.exists(backup));
                if (mode == SaveCase.ASYNC) {
                    // Exact old slot reuse: an evicted member must hydrate from the new generation.
                    var pos = restored.getLastSerializationPointer().chunkPos();
                    level.map.moveToUnloaded(restored, pos);
                    level.clearInMemoryHoldingChunks();
                    ((HoldingGroupAccess) level.map).sablebettertps$engine().getOrLoadHoldingChunk(pos, false);
                    assertNotNull(level.map.getHoldingSubLevel(id));
                }
                checkpoint(level, mode == SaveCase.ASYNC);
                assertNotNull(restored.getLastSerializationPointer(), mode.name());
                assertFalse(Files.exists(backup));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
        checkReopened(folder, id, target);
    }

    @Test
    void firstCommitDoesNotDependOnWorldSave(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runFirstCommit", dir);
    }

    private enum FollowUp { REPACK, DISMANTLE, TELEPORT }

    static void runFirstCommit(Path dir) throws Exception {
        for (var mode : FollowUp.values()) checkFirstCommit(dir.resolve(mode.name()), mode);
    }

    private static void checkFirstCommit(Path dir, FollowUp mode) throws Exception {
        UUID id = UUID.randomUUID();
        UUID archive;
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var level = env.overworld;
                var api = SableStructureApi.get();
                env.createPopulatedShip(level, id, 0, 0, 4, "Source",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                level.map.saveAll();
                var pack = api.pack(PackRequest.of(Level.OVERWORLD, id));
                env.pumpTicks(1);
                archive = pack.getNow(null).archiveId();
                var untouched = env.createPopulatedShip(level, UUID.randomUUID(), 2, 0, 4, "Unrelated",
                        new Vector3d(164, 80, 100), new Vector3d(), new Vector3d());
                var unpack = api.unpack(UnpackRequest.of(archive, Level.OVERWORLD, new Vector3d(164, 80, 100)));
                env.pumpTicks(1);
                assertEquals(MigrationStatus.SUCCESS, unpack.getNow(null).status());
                var live = (ServerSubLevel) level.container.getSubLevel(id);
                assertNull(untouched.getLastSerializationPointer(), "No dimension-wide save");
                if (mode == FollowUp.REPACK) {
                    var repack = api.pack(PackRequest.of(Level.OVERWORLD, id));
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.SUCCESS, repack.getNow(null).status());
                } else if (mode == FollowUp.DISMANTLE) {
                    level.container.removeSubLevel(live, dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason.REMOVED);
                } else {
                    verifyTeleportBarrier(env, live);
                    checkpoint(level, false); // No target save event before restart.
                }
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var active = SableStructureApi.get().archivedIds();
                assertFalse(active.contains(archive));
                assertEquals(mode == FollowUp.REPACK ? 1 : 0, active.size());
                assertEquals(StorageReadStatus.ABSENT, disk(env.overworld).persisted(id));
                assertEquals(mode == FollowUp.TELEPORT ? StorageReadStatus.PRESENT : StorageReadStatus.ABSENT,
                        disk(env.nether).persisted(id));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    private static TeleportRequest toNether(UUID id) {
        return new TeleportRequest(Level.OVERWORLD, id, Level.NETHER, new Vector3d(30, 100, 30),
                null, true, false, TetherPolicy.FAIL_ON_EXTERNAL);
    }

    private static void verifyTeleportBarrier(E2EEnvironment env, ServerSubLevel live) throws IOException {
        var id = live.getUniqueId();
        var api = SableStructureApi.get();
        var blocker = Files.createDirectory(env.rootDir.resolve("nether/.tx_journal.tmp"));
        var refused = api.teleport(toNether(id));
        env.pumpTicks(4);
        assertEquals(MigrationStatus.STAGE_FAILED, refused.getNow(null).status());
        assertSame(live, env.overworld.container.getSubLevel(id));
        assertNull(env.nether.container.getSubLevel(id));
        assertTrue(disk(env.overworld).durable(id, live.getLastSerializationPointer()));
        Files.delete(blocker);
        var tp = api.teleport(toNether(id));
        env.pumpTicks(4);
        assertEquals(MigrationStatus.SUCCESS, tp.getNow(null).status());
        assertEquals(StorageReadStatus.PRESENT, disk(env.nether).persisted(id));
    }

    @Test
    void sealedUnpackRetainsDecisionThroughLockedBackupAndRemoval(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runLockedCleanup", dir);
    }

    static void runLockedCleanup(Path dir) throws Exception {
        UUID tx = UUID.randomUUID(), archive = UUID.randomUUID(), id = UUID.randomUUID();
        var store = StructureVaultStore.open(dirPathVault(dir));
        var wal = InFlightTransferWal.openUnderVault(dirPathVault(dir));
        store.store(dummyArchive(archive, id));
        wal.beginStaging(tx, InFlightTransferWal.Operation.UNPACK, null,
                Level.OVERWORLD.location().toString(), archive, List.of(id));
        assertTrue(store.stageUnlink(archive));
        try (var env = new E2EEnvironment(dir)) {
            var level = env.overworld;
            var live = env.createPopulatedShip(level, id, 0, 0, 4, "Sealed",
                    new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
            level.map.saveAll();
            wal.markTargetDurable(tx);
            try {
                VaultAndWalTest.withDeleteFailure(store.unlinkingPath(archive), () -> {
                    StructureMigrationEngine.onServerStarted(env.server);
                    var api = SableStructureApi.get();
                    assertTrue(Files.exists(wal.walPath(tx)));
                    var pack = api.pack(PackRequest.of(Level.OVERWORLD, id));
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.PREFLIGHT_FAILED, pack.getNow(null).status());
                    var tp = api.teleport(toNether(id));
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.PREFLIGHT_FAILED, tp.getNow(null).status());
                    var delete = api.delete(Level.OVERWORLD, id);
                    env.pumpTicks(1);
                    assertEquals(MigrationStatus.PREFLIGHT_FAILED, delete.getNow(null).status());
                    level.container.removeSubLevel(live, dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason.REMOVED);
                });
                level.storage.flush();
                env.pumpTicks(20);
                assertFalse(Files.exists(wal.walPath(tx)));
                assertFalse(Files.exists(store.unlinkingPath(archive)));
                assertFalse(Files.exists(store.archivePath(archive)));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    @Test
    void durableReceiptRequiresCurrentIndexOwnerAndNoOverlay(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runReceipt", dir);
    }

    static void runReceipt(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            UUID id = UUID.randomUUID();
            var ship = env.createPopulatedShip(env.overworld, id, 0, 0, 4, "Receipt",
                    new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
            env.overworld.map.saveAll();
            var disk = disk(env.overworld);
            var pointer = ship.getLastSerializationPointer();
            assertTrue(disk.durable(id, pointer));
            assertFalse(disk.durable(UUID.randomUUID(), pointer));
            var data = disk.load(pointer.chunkPos(), pointer.local()).value().fullTag();
            assertTrue(disk.stage(pointer, data));
            assertFalse(disk.durable(id, pointer));
            disk.flush();
            var extra = disk.allocate(pointer.chunkPos(), data);
            assertNotNull(extra);
            disk.flush();
            assertFalse(disk.durable(id, extra));
            assertTrue(disk.stage(pointer.chunkPos(), disk.read(pointer.chunkPos()).value()));
            assertFalse(disk.durable(id, pointer));
            disk.flush();
            assertTrue(disk.durable(id, pointer));
        }
    }

    private static SubLevelStorageEngine disk(E2ELevel level) {
        return ((CheckedSubLevelStorage) level.storage).sablebettertps$coordinator();
    }

    private static void checkpoint(E2ELevel level, boolean async) {
        Boolean previous = AsyncSaveScope.enter(async);
        try {
            level.map.saveAll();
            StructureMigrationEngine.onLevelSave(level);
        } finally {
            AsyncSaveScope.exit(previous);
        }
    }

    private static void checkReopened(Path folder, UUID id, Vector3dc target) throws IOException {
        try (var disk = new SubLevelStorageEngine(folder)) {
            var pos = new ChunkPos(BlockPos.containing(target.x(), target.y(), target.z()));
            var index = disk.read(pos).value();
            assertNotNull(index);
            assertEquals(1, index.getSubLevelPointers().size());
            var data = disk.load(pos, index.getSubLevelPointers().iterator().next()).value();
            assertNotNull(data);
            assertEquals(id, data.uuid());
            assertEquals(target.x(), data.pose().position().x(), 1e-6);
        }
    }

    @Test
    void onlyInternalRopesMayBePacked(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "runRopePack", dir);
    }

    private static final class ProbeRope extends RopePhysicsObject {
        ProbeRope(ServerLevel level) {
            super(List.of(new Vector3d(100, 80, 100), new Vector3d(101, 80, 100)), 0.1);
            activate(level);
        }

        void activate(ServerLevel level) {
            active = true;
            handle = (RopeHandle) java.lang.reflect.Proxy.newProxyInstance(
                    RopeHandle.class.getClassLoader(), new Class<?>[]{RopeHandle.class}, (p, m, a) -> null);
            RapierConstraintRegistry.recordRope(level, this, handle);
        }

        void attach(ServerSubLevel start, ServerSubLevel end) {
            setAttachment(RopeHandle.AttachmentPoint.START, points.getFirst(), start);
            setAttachment(RopeHandle.AttachmentPoint.END, points.getLast(), end);
        }
    }

    static void runRopePack(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                var ship = env.createPopulatedShip(env.overworld, UUID.randomUUID(), 0, 0, -4, "Rope",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());
                var other = env.createPopulatedShip(env.overworld, UUID.randomUUID(), 1, 0, -4, "Other",
                        new Vector3d(101, 80, 100), new Vector3d(), new Vector3d());
                var rope = new ProbeRope(env.overworld);
                rope.attach(ship, null);
                checkBlocked(env, ship, 101);
                rope.attach(null, ship);
                checkBlocked(env, ship, 100);
                rope.attach(ship, other);
                checkBlocked(env, ship, 101);
                checkBlocked(env, other, 100);
                rope.onRemoved();
                rope.activate(env.overworld);
                rope.setAttachment(RopeHandle.AttachmentPoint.START, new Vector3d(), other);
                checkBlocked(env, other, 101);
                rope.attach(ship, ship);
                var removed = new ProbeRope(env.overworld);
                removed.attach(null, ship);
                removed.onRemoved();
                var api = SableStructureApi.get();
                var pack = api.pack(PackRequest.of(Level.OVERWORLD, ship.getUniqueId()));
                env.pumpTicks(4);
                assertEquals(MigrationStatus.SUCCESS, pack.getNow(null).status());
                assertEquals(1, pack.join().affectedSubLevelCount());
                assertSame(other, env.overworld.container.getSubLevel(other.getUniqueId()));
                var unpack = api.unpack(UnpackRequest.of(pack.join().archiveId(), Level.NETHER, new Vector3d(3, 84, 6)));
                env.pumpTicks(4);
                assertEquals(MigrationStatus.SUCCESS, unpack.getNow(null).status());
                assertNotNull(env.nether.container.getSubLevel(ship.getUniqueId()));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    private static void checkBlocked(E2EEnvironment env, ServerSubLevel ship, int anchorX) {
        var api = SableStructureApi.get();
        var pack = api.pack(PackRequest.of(Level.OVERWORLD, ship.getUniqueId()));
        env.pumpTicks(4);
        assertEquals(MigrationStatus.EXTERNAL_TETHER_BLOCKED, pack.getNow(null).status());
        assertEquals(new BlockPos(anchorX, 80, 100), pack.join().blockingPos());
        assertSame(ship, env.overworld.container.getSubLevel(ship.getUniqueId()));
        assertTrue(api.archivedIds().isEmpty());
    }

    // -------------------------------------------------------------------------
    // (a) Pack -> Unpack cross-dimension + PlotDelta + Contributor + Anti-dupe
    // -------------------------------------------------------------------------

    static void runPackAndUnpackE2E(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                UUID shipAId = UUID.randomUUID();
                UUID shipBId = UUID.randomUUID();

                ServerSubLevel shipA = env.createPopulatedShip(env.overworld, shipAId, 0, 0, -4, "Flagship",
                        new Vector3d(100, 80, 100), new Vector3d(4.0, 0.5, -2.0), new Vector3d(0.0, 0.25, 0.0));
                ServerSubLevel shipB = env.createPopulatedShip(env.overworld, shipBId, 1, 0, -4, "Turret",
                        new Vector3d(108, 80, 100), new Vector3d(4.0, 0.5, -2.0), new Vector3d(0.0, 0.25, 0.0));

                // Place a ChestBlockEntity on shipA storing a plot-space reference to shipB's block!
                BlockPos posOnA = shipA.getPlot().getCenterBlock().atY(-60);
                BlockPos posOnB = shipB.getPlot().getCenterBlock().atY(-60);
                placeBlockWithCustomChest(env.overworld, shipA, posOnA, posOnB);

                // Register connectivity + migration contributors
                var restoredDeltas = new HashMap<UUID, PlotDelta>();
                var restoredPayloads = new HashMap<UUID, String>();
                var seenRelPlots = new HashMap<UUID, int[]>();

                StructureConnectivityContributor connContrib = new StructureConnectivityContributor() {
                    @Override public String modId() { return "e2e_conn_" + shipAId; }
                    @Override public void collectEdges(ServerLevel level, ServerSubLevel source, MigrationQuery query, EdgeSink sink) {
                        seenRelPlots.put(source.getUniqueId(), new int[]{query.relativePlotX(), query.relativePlotZ()});
                        if (source.getUniqueId().equals(shipAId)) {
                            sink.acceptSubLevel(shipBId, EdgeKind.RIGID_COMPONENT, posOnA.asLong());
                        }
                    }
                };
                StructureMigrationContributor migContrib = new StructureMigrationContributor() {
                    @Override public String modId() { return "e2e_mig_" + shipAId; }
                    @Override public boolean mayAffect(MigrationQuery query) {
                        return query.mayContainBlock(Blocks.CHEST);
                    }
                    @Override public boolean capture(MigrationQuery query, CompoundTag out) {
                        out.putString("tag", "state_" + query.relativePlotX() + "_" + query.relativePlotZ());
                        return true;
                    }
                    @Override public void restore(ServerLevel dstLevel, ServerSubLevel dstSub, PlotDelta delta, CompoundTag data) {
                        restoredDeltas.put(dstSub.getUniqueId(), delta);
                        restoredPayloads.put(dstSub.getUniqueId(), data.getString("tag"));
                    }
                };
                SableStructureApi.registerConnectivityContributor(connContrib);
                SableStructureApi.registerMigrationContributor(migContrib);

                var group = new TestGroup(shipAId, shipBId, posOnA, posOnB);
                SableStructureApi.registerGroupContributor(group);
                var api = SableStructureApi.get();
                var denied = api.pack(PackRequest.of(Level.OVERWORLD, shipAId), members -> null);
                env.pumpTicks(2);
                assertEquals(MigrationStatus.INVALID_REQUEST, denied.getNow(null).status());
                assertSame(shipA, env.overworld.container.getSubLevel(shipAId));
                var blocked = api.pack(PackRequest.of(Level.OVERWORLD, shipAId));
                env.pumpTicks(2);
                assertEquals(MigrationStatus.EXTERNAL_TETHER_BLOCKED, blocked.getNow(null).status());
                assertEquals(posOnB, blocked.getNow(null).blockingPos());
                assertTrue(api.archivedIds().isEmpty());
                group.external = false;
                new ProbeRope(env.overworld).attach(shipB, shipA);

                // 1. Pack connected component
                CompletableFuture<MigrationResult> packFuture = SableStructureApi.get().pack(
                        new PackRequest(Level.OVERWORLD, shipAId, true, TetherPolicy.FAIL_ON_EXTERNAL, "PackedFleet"),
                        members -> {
                            assertEquals(List.of(shipA, shipB), members);
                            var metadata = new CompoundTag();
                            metadata.putUUID("claim", shipAId);
                            return metadata;
                        });
                env.pumpTicks(4);
                MigrationResult packRes = packFuture.getNow(null);
                assertNotNull(packRes);
                assertEquals(MigrationStatus.SUCCESS, packRes.status(), "pack failed: " + packRes.message());
                assertEquals(2, packRes.affectedSubLevelCount());
                assertNotNull(packRes.archiveId());

                // Verify relativePlotX/Z were 0..1 (not 10000..10001)
                assertArrayEquals(new int[]{0, 0}, seenRelPlots.get(shipAId));
                assertArrayEquals(new int[]{1, 0}, seenRelPlots.get(shipBId));

                // Source container & directory cleaned, archive .dat persisted
                assertNull(env.overworld.container.getSubLevel(shipAId));
                assertNull(env.overworld.container.getSubLevel(shipBId));
                assertTrue(env.overworld.container.getOccupancy().isEmpty());
                StructureDirectorySavedData directory = StructureDirectorySavedData.getOrCreate(env.server);
                assertFalse(directory.isLive(shipAId));
                assertFalse(directory.isLive(shipBId));
                Path vaultDir = dirPathVault(env.rootDir);
                assertTrue(Files.exists(vaultDir.resolve(packRes.archiveId() + ".dat")));

                // Pre-occupy slot (0, 0) in Nether so unpack allocates (1, 0) and (2, 0)
                env.nether.container.getOccupancy().set(env.nether.container.getIndex(0, 0));

                // 2. Unpack into Nether (height [0, 256), forcing vertical centering from section -4)
                var archiveId = packRes.archiveId();
                assertTrue(api.archivedIds().contains(archiveId));
                assertEquals(shipAId, api.archiveMetadata(archiveId).orElseThrow().getUUID("claim"));
                var request = UnpackRequest.of(archiveId, Level.NETHER, new Vector3d(50, 120, 50));
                var unclaimed = api.unpack(request);
                env.pumpTicks(2);
                assertEquals(MigrationStatus.INVALID_REQUEST, unclaimed.getNow(null).status());

                for (int attempt = 1; attempt <= 3; attempt++) {
                    if (attempt == 3) group.failDecisionIn = vaultDir.resolve("in_flight");
                    var failed = api.unpack(archiveId, metadata -> request);
                    env.pumpTicks(2);
                    assertEquals(MigrationStatus.STAGE_FAILED, failed.getNow(null).status());
                    assertEquals(attempt, group.rollbacks);
                    assertNull(env.nether.container.getSubLevel(shipAId));
                    assertNull(env.nether.container.getSubLevel(shipBId));
                    assertTrue(api.archivedIds().contains(archiveId));
                }
                assertTrue(group.publishedBeforeRollback, "WAL failure must exercise already published slots");
                env.nether.storage.flush();
                assertEquals(StorageReadStatus.ABSENT, disk(env.nether).persisted(shipAId));
                assertEquals(StorageReadStatus.ABSENT, disk(env.nether).persisted(shipBId));
                CompletableFuture<MigrationResult> unpackFuture = api.unpack(archiveId,
                        data -> shipAId.equals(data.getUUID("claim")) ? request : null);
                env.pumpTicks(4);
                MigrationResult unpackRes = unpackFuture.getNow(null);
                assertNotNull(unpackRes);
                assertEquals(MigrationStatus.SUCCESS, unpackRes.status(), "unpack failed: " + unpackRes.message());
                assertEquals(2, unpackRes.affectedSubLevelCount());
                assertTrue(group.restored);
                assertEquals(1, group.notifications);
                assertFalse(api.archivedIds().contains(archiveId));

                ServerSubLevel newA = (ServerSubLevel) env.nether.container.getSubLevel(shipAId);
                ServerSubLevel newB = (ServerSubLevel) env.nether.container.getSubLevel(shipBId);
                assertNotNull(newA);
                assertNotNull(newB);
                assertTrue(directory.isLive(shipAId));
                assertTrue(directory.isLive(shipBId));

                // Verify Rapier collider submission, stats update, startTickingChunk, heightmap, and velocity restore
                assertTrue(env.nether.pipeline.addedSections > 0, "Rapier voxel sections must be submitted");
                assertTrue(env.nether.startedTickingChunks > 0, "dstLevel.startTickingChunk must be invoked to unpack scheduled ticks");
                assertTrue(env.nether.pipeline.statsChangedIds.contains(shipAId), "pipeline.onStatsChanged must be called");
                assertTrue(env.nether.pipeline.statsChangedIds.contains(shipBId));
                Vector3d restoredLinA = env.nether.pipeline.linearVelocities.get(shipAId);
                assertNotNull(restoredLinA);
                assertEquals(4.0, restoredLinA.x, 1e-6);
                assertEquals(0.5, restoredLinA.y, 1e-6);
                assertEquals(-2.0, restoredLinA.z, 1e-6);

                // Verify contributor O(1) mayAffect short-circuit (shipA has CHEST -> restored; shipB has only STONE -> skipped)
                PlotDelta deltaA = restoredDeltas.get(shipAId);
                assertNotNull(deltaA);
                assertNull(restoredDeltas.get(shipBId), "mayAffect must short-circuit shipB which has no CHEST");
                assertEquals("state_0_0", restoredPayloads.get(shipAId));
                assertEquals(1, deltaA.deltaPlotX());
                assertTrue(deltaA.deltaSectionY() > 0, "Expected vertical shift from overworld -4 into nether >=0");

                PlotDelta deltaB = new PlotDelta(
                        ChunkSectionMigrator.relativePlotX(env.nether.container, newB.getPlot()) - 1,
                        deltaA.deltaSectionY(),
                        ChunkSectionMigrator.relativePlotZ(env.nether.container, newB.getPlot())
                );
                BlockPos translatedChestPos = deltaA.translate(posOnA);
                LevelChunk migratedChunk = env.nether.getChunkAt(translatedChestPos);
                assertTrue(migratedChunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                        translatedChestPos.getX() & 15, translatedChestPos.getZ() & 15) > env.nether.getMinBuildHeight(),
                        "Heightmap must be primed on migrated chunk");
                BlockEntity migratedBe = migratedChunk.getBlockEntity(translatedChestPos);
                assertInstanceOf(ChestBlockEntity.class, migratedBe, "ChestBlockEntity should exist at translated plot position");
                var migratedChest = (ChestBlockEntity) migratedBe;
                var migratedStack = migratedChest.getItem(0);
                assertFalse(migratedStack.isEmpty(), "ItemStack inside ChestBlockEntity must survive migration");
                var customData = migratedStack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
                assertNotNull(customData);
                assertEquals(deltaB.translate(posOnB).asLong(), customData.copyTag().getLong("LinkedTargetPos"));

                assertFalse(Files.exists(vaultDir.resolve(packRes.archiveId() + ".dat")));
                assertFalse(Files.exists(vaultDir.resolve(packRes.archiveId() + ".dat.unlinking")));
                assertTrue(disk(env.nether).durable(shipAId, newA.getLastSerializationPointer()));
                assertTrue(disk(env.nether).durable(shipBId, newB.getLastSerializationPointer()));
                try (var walStream = Files.list(vaultDir.resolve("in_flight"))) {
                    assertEquals(0, walStream.count(), "WAL directory must be empty after checkpoint save");
                }

                // 3. Replay unpack with same archiveId -> ARCHIVE_NOT_FOUND
                CompletableFuture<MigrationResult> replayFuture = SableStructureApi.get().unpack(
                        new UnpackRequest(packRes.archiveId(), Level.NETHER, new Vector3d(60, 120, 60), null));
                env.pumpTicks(2);
                assertEquals(MigrationStatus.ARCHIVE_NOT_FOUND, replayFuture.getNow(null).status());
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    // -------------------------------------------------------------------------
    private static final class TestGroup implements StructureGroupContributor {
        final UUID root;
        final UUID child;
        final BlockPos owner;
        final BlockPos endpoint;
        boolean external = true;
        boolean restored;
        Path failDecisionIn;
        boolean publishedBeforeRollback;
        int notifications;
        int rollbacks;

        TestGroup(UUID root, UUID child, BlockPos owner, BlockPos endpoint) {
            this.root = root;
            this.child = child;
            this.owner = owner;
            this.endpoint = endpoint;
        }

        @Override public String modId() { return "test_group_" + root; }

        @Override public BlockPos capture(Source source, CompoundTag data) {
            if (!root.equals(source.members().getFirst().getUniqueId())) return null;
            assertTrue(source.contains(owner));
            assertTrue(source.contains(endpoint));
            assertFalse(source.contains(BlockPos.ZERO));
            assertTrue(source.blockEntities().anyMatch(tag -> owner.equals(BlockEntity.getPosFromTag(tag))));
            if (external) return endpoint;
            data.putLong("sink", endpoint.asLong());
            return null;
        }

        @Override public Placement begin(Target target, CompoundTag data) {
            if (data.isEmpty()) return members -> {};
            return new Placement() {
                boolean remapped;
                List<ServerSubLevel> decisionGroup;

                @Override public void remapBlockEntity(UUID id, CompoundTag original, CompoundTag translated) {
                    if (!root.equals(id)) return;
                    assertEquals(owner, BlockEntity.getPosFromTag(original));
                    assertEquals(target.translate(owner), BlockEntity.getPosFromTag(translated));
                    if (rollbacks == 0) throw new IllegalStateException("BE failed before first plot completed");
                    remapped = true;
                }

                @Override public void afterStaging(List<ServerSubLevel> members) {
                    assertTrue(remapped);
                    assertTrue(target.unpacking());
                    assertEquals(child, members.get(1).getUniqueId());
                    assertEquals(target.delta(child).translate(endpoint), target.translate(BlockPos.of(data.getLong("sink"))));
                    assertNull(target.translate(BlockPos.ZERO));
                    assertTrue(SableStructureApi.get().isMigrating(child));
                    if (rollbacks == 1) throw new IllegalStateException("Graph restoration aborted");
                    if (failDecisionIn != null) {
                        decisionGroup = members;
                        try (var paths = Files.newDirectoryStream(failDecisionIn, "*.wal")) {
                            var wal = paths.iterator().next();
                            Files.createDirectory(wal.resolveSibling(wal.getFileName() + ".tmp"));
                            failDecisionIn = null;
                        } catch (IOException ex) {
                            throw new java.io.UncheckedIOException(ex);
                        }
                    }
                    restored = true;
                }

                @Override public void rollback() {
                    if (decisionGroup != null) {
                        publishedBeforeRollback = decisionGroup.stream().allMatch(m -> m.getLastSerializationPointer() != null);
                    }
                    rollbacks++;
                }

                @Override public void afterCommit() {
                    notifications++;
                }
            };
        }
    }

    // (b) Same-dim fast path, cross-dim group tp, unloaded .sable delete, shutdown lifecycle
    // -------------------------------------------------------------------------

    static void runTeleportUnloadedDeleteAndLifecycleE2E(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                // 1. Same-dimension fast path teleport with 90-degree yaw rotation
                UUID fastId = UUID.randomUUID();
                ServerSubLevel fastShip = env.createPopulatedShip(env.overworld, fastId, 0, 0, 4, "FastShip",
                        new Vector3d(10, 70, 10), new Vector3d(2.0, 0.0, 0.0), new Vector3d(0.0, 0.0, 0.0));
                int origPlotX = fastShip.getPlot().plotPos.x;
                int origPlotZ = fastShip.getPlot().plotPos.z;
                Quaterniond yaw90 = new Quaterniond().rotateY(Math.PI / 2.0);

                CompletableFuture<MigrationResult> sameDimFuture = SableStructureApi.get().teleport(
                        new TeleportRequest(Level.OVERWORLD, fastId, Level.OVERWORLD,
                                new Vector3d(200, 90, 200), yaw90, true, false, TetherPolicy.FAIL_ON_EXTERNAL));
                env.pumpTicks(4);
                MigrationResult sameRes = sameDimFuture.getNow(null);
                assertEquals(MigrationStatus.SUCCESS, sameRes.status(), "same-dim tp failed: " + sameRes.message());
                assertEquals(origPlotX, fastShip.getPlot().plotPos.x);
                assertEquals(origPlotZ, fastShip.getPlot().plotPos.z);
                assertEquals(200.0, fastShip.logicalPose().position().x(), 1e-6);
                Vector3d rotatedVel = env.overworld.pipeline.linearVelocities.get(fastId);
                assertEquals(0.0, rotatedVel.x, 1e-5);
                assertEquals(-2.0, rotatedVel.z, 1e-5);

                // 2. Cross-dimension teleport (Overworld -> Nether)
                CompletableFuture<MigrationResult> crossDimFuture = SableStructureApi.get().teleport(
                        new TeleportRequest(Level.OVERWORLD, fastId, Level.NETHER,
                                new Vector3d(30, 100, 30), null, true, false, TetherPolicy.FAIL_ON_EXTERNAL));
                env.pumpTicks(4);
                MigrationResult crossRes = crossDimFuture.getNow(null);
                assertEquals(MigrationStatus.SUCCESS, crossRes.status(), "cross-dim tp failed: " + crossRes.message());
                assertNull(env.overworld.container.getSubLevel(fastId));
                assertNotNull(env.nether.container.getSubLevel(fastId));

                // 3. Unloaded .sable disk hydration + delete (must not throw UnsupportedOperationException)
                UUID unloadedId = UUID.randomUUID();
                ServerSubLevel unloadedShip = env.createPopulatedShip(env.overworld, unloadedId, 2, 0, 4, "UnloadedShip",
                        new Vector3d(40, 70, 40), new Vector3d(), new Vector3d());
                ChunkPos holdPos = new ChunkPos(BlockPos.containing(40, 70, 40));
                env.overworld.map.moveToUnloaded(unloadedShip, holdPos);
                env.overworld.map.saveAll();
                env.overworld.clearInMemoryHoldingChunks();
                assertNull(env.overworld.container.getSubLevel(unloadedId));
                assertNull(env.overworld.map.getHoldingSubLevel(unloadedId));

                CompletableFuture<MigrationResult> deleteFuture = SableStructureApi.get().delete(Level.OVERWORLD, unloadedId);
                env.pumpTicks(4);
                MigrationResult delRes = deleteFuture.getNow(null);
                assertEquals(MigrationStatus.SUCCESS, delRes.status(), "unloaded delete failed: " + delRes.message());
                assertNull(env.overworld.container.getSubLevel(unloadedId));
                assertFalse(StructureDirectorySavedData.getOrCreate(env.server).isLive(unloadedId));

                // 4. Shutdown sequence: ServerStoppingEvent -> LevelEvent.Save (flushes WAL) -> ServerStoppedEvent
                StructureMigrationEngine.onServerStopping(env.server);
                // New requests rejected while stopping
                CompletableFuture<MigrationResult> rejected = SableStructureApi.get().delete(Level.NETHER, fastId);
                assertEquals(MigrationStatus.PREFLIGHT_FAILED, rejected.getNow(null).status());
                // Shutdown saves still flush WAL while activeEngine is alive
                env.nether.map.saveAll();
                StructureMigrationEngine.onLevelSave(env.overworld);
                StructureMigrationEngine.onLevelSave(env.nether);
                Path walDir = dirPathVault(env.rootDir).resolve("in_flight");
                try (var walStream = Files.list(walDir)) {
                    assertEquals(0, walStream.count(), "Shutdown LevelEvent.Save must flush pending WAL files");
                }
                StructureMigrationEngine.onServerStopped(env.server);
                assertNull(SableStructureApi.getOrNull());
                assertNull(StructureMigrationEngine.getActive());

                // Second server start in fresh session
                StructureMigrationEngine.onServerStarted(env.server);
                assertNotNull(SableStructureApi.getOrNull());
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    // -------------------------------------------------------------------------
    // (c) Crash recovery: STAGING rollback & COMMITTED_PENDING_FLUSH disk reconciliation
    // -------------------------------------------------------------------------

    static void runCrashRecoveryE2E(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            Path vaultDir = dirPathVault(env.rootDir);
            StructureVaultStore store = StructureVaultStore.open(vaultDir);
            InFlightTransferWal wal = InFlightTransferWal.openUnderVault(vaultDir);

            // Scenario 1: STAGING crash leaves a residual sub-level in Nether -> startup must purge it
            UUID stagingGhostId = UUID.randomUUID();
            env.createPopulatedShip(env.nether, stagingGhostId, 0, 0, 4, "StagingGhost",
                    new Vector3d(10, 80, 10), new Vector3d(), new Vector3d());
            UUID stagingTx = UUID.randomUUID();
            wal.beginStaging(stagingTx, InFlightTransferWal.Operation.TELEPORT,
                    Level.OVERWORLD.location().toString(), Level.NETHER.location().toString(),
                    null, List.of(stagingGhostId));

            // Scenario 2: COMMITTED_PENDING_FLUSH UNPACK where target is NOT persisted -> rollbackUnlink (.unlinking -> .dat)
            UUID rollbackArchiveId = UUID.randomUUID();
            UUID rollbackShipId = UUID.randomUUID();
            store.store(dummyArchive(rollbackArchiveId, rollbackShipId));
            assertTrue(store.stageUnlink(rollbackArchiveId));
            UUID unpackRollbackTx = UUID.randomUUID();
            wal.beginStaging(unpackRollbackTx, InFlightTransferWal.Operation.UNPACK,
                    null, Level.NETHER.location().toString(), rollbackArchiveId, List.of(rollbackShipId));
            wal.markCommittedPendingFlush(unpackRollbackTx);

            // Scenario 3: COMMITTED_PENDING_FLUSH UNPACK where target IS persisted on disk (.sable, unloaded chunk!) -> finalizeUnlinked
            UUID rollForwardArchiveId = UUID.randomUUID();
            UUID rollForwardShipId = UUID.randomUUID();
            store.store(dummyArchive(rollForwardArchiveId, rollForwardShipId));
            assertTrue(store.stageUnlink(rollForwardArchiveId));
            ServerSubLevel persistedShip = env.createPopulatedShip(env.nether, rollForwardShipId, 1, 0, 4, "PersistedOnDisk",
                    new Vector3d(50, 80, 50), new Vector3d(), new Vector3d());
            env.nether.map.moveToUnloaded(persistedShip, new ChunkPos(3, 3));
            env.nether.map.saveAll();
            env.nether.clearInMemoryHoldingChunks();
            assertNull(env.nether.container.getSubLevel(rollForwardShipId));
            assertNull(env.nether.map.getHoldingSubLevel(rollForwardShipId));
            assertEquals(StorageReadStatus.PRESENT, disk(env.nether).persisted(rollForwardShipId));
            UUID unpackForwardTx = UUID.randomUUID();
            wal.beginStaging(unpackForwardTx, InFlightTransferWal.Operation.UNPACK,
                    null, Level.NETHER.location().toString(), rollForwardArchiveId, List.of(rollForwardShipId));
            wal.markCommittedPendingFlush(unpackForwardTx);

            // Scenario 4: COMMITTED_PENDING_FLUSH TELEPORT where target NOT persisted -> surviving source ship MUST be preserved
            UUID survivorId = UUID.randomUUID();
            env.createPopulatedShip(env.overworld, survivorId, 0, 0, 4, "Survivor",
                    new Vector3d(20, 80, 20), new Vector3d(), new Vector3d());
            UUID tpCrashTx = UUID.randomUUID();
            wal.beginStaging(tpCrashTx, InFlightTransferWal.Operation.TELEPORT,
                    Level.OVERWORLD.location().toString(), Level.NETHER.location().toString(),
                    null, List.of(survivorId));
            wal.markCommittedPendingFlush(tpCrashTx);

            env.overworld.map.saveAll();

            // Boot engine -> runs startup recovery
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                assertNull(env.nether.container.getSubLevel(stagingGhostId), "STAGING ghost must be purged");
                assertTrue(Files.exists(vaultDir.resolve(rollbackArchiveId + ".dat")),
                        "Unpersisted UNPACK must roll back .dat.unlinking -> .dat");
                assertFalse(Files.exists(vaultDir.resolve(rollbackArchiveId + ".dat.unlinking")));
                assertFalse(Files.exists(vaultDir.resolve(rollForwardArchiveId + ".dat")),
                        "Persisted UNPACK (disk .sable) must finalize and delete .dat.unlinking");
                assertFalse(Files.exists(vaultDir.resolve(rollForwardArchiveId + ".dat.unlinking")));
                assertNotNull(env.overworld.container.getSubLevel(survivorId),
                        "Surviving source ship must be preserved when target dimension was not persisted");
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    // -------------------------------------------------------------------------
    // (d) Dedicated Server classloader isolation
    // -------------------------------------------------------------------------

    static void runDedicatedServerIsolationE2E(Path dir) throws Exception {
        ClassLoader parent = MigrationEndToEndTest.class.getClassLoader();
        ClassLoader serverOnlyLoader = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (isBlockedClientClass(name)) {
                    throw new ClassNotFoundException("Blocked client class on dedicated server: " + name);
                }
                if (name.startsWith("com.moepus.sablebettertps.")) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) return loaded;
                    try (var in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                        if (in == null) throw new ClassNotFoundException(name);
                        byte[] bytes = in.readAllBytes();
                        Class<?> defined = defineClass(name, bytes, 0, bytes.length);
                        if (resolve) resolveClass(defined);
                        return defined;
                    } catch (IOException ex) {
                        throw new ClassNotFoundException(name, ex);
                    }
                }
                return super.loadClass(name, resolve);
            }

            private boolean isBlockedClientClass(String name) {
                return name.startsWith("net.minecraft.client.")
                        || name.startsWith("dev.ryanhcode.sable.SableClient")
                        || name.startsWith("dev.ryanhcode.sable.network.client.")
                        || name.startsWith("dev.ryanhcode.sable.network.udp.handler.SableUDPChannelHandlerClient");
            }
        };

        // Verify MixinPlugin rejects all 3 client mixins and accepts RapierConstraintTrackingMixin
        var pluginCls = serverOnlyLoader.loadClass(MixinPlugin.class.getName());
        var cfgCls = serverOnlyLoader.loadClass(SableBetterTpsConfig.class.getName());
        Object defaultCfg = cfgCls.getMethod("defaults").invoke(null);
        var shouldApply = pluginCls.getDeclaredMethod("shouldApply", String.class, String.class, cfgCls, Predicate.class);
        shouldApply.setAccessible(true);
        Predicate<String> serverClassPresent = name -> !name.startsWith("net.minecraft.client.");

        assertFalse((Boolean) shouldApply.invoke(null, "net.minecraft.client.Minecraft",
                "com.moepus.sablebettertps.mixin.migration.MinecraftDimensionChangeMixin", defaultCfg, serverClassPresent));
        assertFalse((Boolean) shouldApply.invoke(null, "dev.ryanhcode.sable.network.client.ClientSableInterpolationState",
                "com.moepus.sablebettertps.mixin.migration.ClientSableInterpolationStateMixin", defaultCfg, serverClassPresent));
        assertFalse((Boolean) shouldApply.invoke(null, "dev.ryanhcode.sable.network.udp.handler.SableUDPChannelHandlerClient",
                "com.moepus.sablebettertps.mixin.migration.SableUDPChannelHandlerClientMixin", defaultCfg, serverClassPresent));
        assertTrue((Boolean) shouldApply.invoke(null, "dev.ryanhcode.sable.physics.impl.rapier.RapierPhysicsPipeline",
                "com.moepus.sablebettertps.mixin.migration.RapierConstraintTrackingMixin", defaultCfg, serverClassPresent));

        // Verify migration mixins remain active even when lifecycleGuard and trackingSync are disabled
        Object disabledCfg = cfgCls.getConstructor(boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, int.class)
                .newInstance(false, false, false, false, false, 0);
        assertTrue((Boolean) shouldApply.invoke(null, "dev.ryanhcode.sable.physics.impl.rapier.RapierPhysicsPipeline",
                "com.moepus.sablebettertps.mixin.migration.RapierConstraintTrackingMixin", disabledCfg, serverClassPresent));

        // Load & resolve all server-reachable classes under the client-stripped classloader
        for (String clsName : List.of(
                SableBetterTps.class.getName(),
                StructureMigrationEngine.class.getName(),
                "com.moepus.sablebettertps.migration.engine.MigrationRecoveryOps",
                "com.moepus.sablebettertps.migration.engine.SubLevelTicketOps",
                ChunkSectionMigrator.class.getName(),
                EntityMigrationPipeline.class.getName(),
                ConnectivityResolver.class.getName(),
                RapierConstraintRegistry.class.getName())) {
            Class<?> loaded = Class.forName(clsName, false, serverOnlyLoader);
            assertNotNull(loaded.getDeclaredMethods());
        }
    }

    // -------------------------------------------------------------------------
    // (e) Real EntityMigrationPipeline, riding tree, hydration timeout
    // -------------------------------------------------------------------------

    static void runEntitiesHeightmapAndTimeoutE2E(Path dir) throws Exception {
        try (var env = new E2EEnvironment(dir)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                UUID shipId = UUID.randomUUID();
                ServerSubLevel ship = env.createPopulatedShip(env.overworld, shipId, 0, 0, 4, "EntityShip",
                        new Vector3d(100, 80, 100), new Vector3d(), new Vector3d());

                // 1. Plot-resident Minecart (!shouldKick) + world-space ArmorStand (shouldKick) riding it
                var minecartHolder = (Holder.Reference<net.minecraft.world.entity.EntityType<?>>)
                        net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.wrapAsHolder(
                                net.minecraft.world.entity.EntityType.MINECART);
                HoldingFixture.set(Holder.Reference.class, minecartHolder, "tags",
                        Set.of(dev.ryanhcode.sable.index.SableTags.RETAIN_IN_SUB_LEVEL));

                var plotCenter = ship.getPlot().getCenterBlock();
                Entity minecart = createBareEntity(env.overworld, net.minecraft.world.entity.EntityType.MINECART,
                        plotCenter.getX() + 0.5, 68.0, plotCenter.getZ() + 0.5);
                Entity passenger = createBareEntity(env.overworld, net.minecraft.world.entity.EntityType.ARMOR_STAND,
                        100.0, 80.5, 100.0);
                HoldingFixture.set(Entity.class, minecart, "passengers", com.google.common.collect.ImmutableList.of(passenger));
                HoldingFixture.set(Entity.class, passenger, "vehicle", minecart);
                env.overworld.addFreshEntity(minecart);
                env.overworld.addFreshEntity(passenger);
                assertFalse(dev.ryanhcode.sable.api.entity.EntitySubLevelUtil.shouldKick(minecart));
                assertTrue(dev.ryanhcode.sable.api.entity.EntitySubLevelUtil.shouldKick(passenger));

                // Plan world entities: Plot-resident minecart MUST NOT be in world entity list,
                // while passenger MUST be included and ridingTree MUST record minecart -> [passenger].
                assertEquals(1, EntityMigrationPipeline.collectPlotResidentEntities(env.overworld, ship).size(),
                        "collectPlotResidentEntities must find the Plot-resident minecart");
                EntityMigrationPipeline.WorldEntityPlan plan =
                        EntityMigrationPipeline.planWorldEntities(env.overworld, List.of(ship));
                assertEquals(1, plan.entities().size(), "Only shouldKick passenger should be in WorldEntityPlan");
                assertEquals(passenger.getUUID(), plan.entities().get(0).uuid());
                assertTrue(plan.ridingTree().containsKey(minecart.getUUID()),
                        "ridingTree must retain link from Plot-resident vehicle to world passenger");
                assertEquals(List.of(passenger.getUUID()), plan.ridingTree().get(minecart.getUUID()));

                // 2. Hydration timeout MUST fail with PREFLIGHT_FAILED (never fall through into unloaded chunks)
                env.nether.destinationTicking = false;
                CompletableFuture<MigrationResult> timeoutFuture = SableStructureApi.get().teleport(
                        new TeleportRequest(Level.OVERWORLD, shipId, Level.NETHER,
                                new Vector3d(50, 90, 50), null, true, false, TetherPolicy.FAIL_ON_EXTERNAL));
                env.pumpTicks(45);
                MigrationResult timeoutRes = timeoutFuture.getNow(null);
                assertNotNull(timeoutRes);
                assertEquals(MigrationStatus.PREFLIGHT_FAILED, timeoutRes.status(),
                        "Hydration timeout must reject cleanly with PREFLIGHT_FAILED");
                assertNotNull(env.overworld.container.getSubLevel(shipId),
                        "Source ship must remain intact after hydration timeout");
                assertNull(env.nether.container.getSubLevel(shipId));
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    static void runForbiddenBlockTagsE2E(Path worldRoot) throws Exception {
        // Verify fluent request factories
        UUID sampleId = UUID.randomUUID();
        PackRequest fluentPack = PackRequest.of(Level.OVERWORLD, sampleId)
                .withIncludeConnected(false)
                .withTetherPolicy(TetherPolicy.SEVER_EXTERNAL)
                .withDisplayName("Custom");
        assertFalse(fluentPack.includeConnected());
        assertEquals(TetherPolicy.SEVER_EXTERNAL, fluentPack.tetherPolicy());
        assertEquals("Custom", fluentPack.displayNameOverride());

        Quaterniond yaw90 = new Quaterniond().rotateY(Math.PI * 0.5);
        UnpackRequest fluentUnpack = UnpackRequest.of(sampleId, Level.NETHER, new Vector3d(1, 2, 3))
                .withOrientation(yaw90);
        assertNotNull(fluentUnpack.targetOrientation());

        TeleportRequest fluentTp = TeleportRequest.of(Level.OVERWORLD, sampleId, Level.NETHER, new Vector3d(4, 5, 6))
                .withOrientation(yaw90)
                .withIncludeConnected(false)
                .withIncludeWorldEntities(false)
                .withTetherPolicy(TetherPolicy.SEVER_EXTERNAL);
        assertFalse(fluentTp.includeConnected());
        assertFalse(fluentTp.includeWorldEntities());
        assertEquals(TetherPolicy.SEVER_EXTERNAL, fluentTp.tetherPolicy());
        assertNotNull(fluentTp.targetOrientation());

        try (var env = new E2EEnvironment(worldRoot)) {
            // Bind CANNOT_PACK -> BEDROCK and CANNOT_TELEPORT -> OBSIDIAN in built-in block registry
            BuiltInRegistries.BLOCK.bindTags(Map.of(
                    SableStructureTags.CANNOT_PACK, List.of(Blocks.BEDROCK.builtInRegistryHolder()),
                    SableStructureTags.CANNOT_TELEPORT, List.of(Blocks.OBSIDIAN.builtInRegistryHolder())
            ));
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                SableStructureApi api = SableStructureApi.get();

                // 1) Root ship containing a CANNOT_PACK block (BEDROCK) must fail pack with PACK_FORBIDDEN_BLOCK
                UUID shipId = UUID.randomUUID();
                ServerSubLevel ship = env.createPopulatedShip(
                        env.overworld, shipId, 2, 2, 4, "TaggedShip",
                        new Vector3d(0.0, 80.0, 0.0), new Vector3d(), new Vector3d());
                ChunkPos globalChunk = ship.getPlot().toGlobal(new ChunkPos(0, 0));
                LevelChunk chunk = ship.getPlot().getChunk(new ChunkPos(0, 0));
                assertNotNull(chunk);
                int secIdx = env.overworld.getSectionIndex(64);
                BlockPos bedrockPos = new BlockPos(globalChunk.getMinBlockX() + 6, 64 + 4, globalChunk.getMinBlockZ() + 7);
                chunk.getSections()[secIdx].setBlockState(6, 4, 7, Blocks.BEDROCK.defaultBlockState(), false);
                chunk.getSections()[secIdx].recalcBlockCounts();

                CompletableFuture<MigrationResult> packBlocked = api.pack(PackRequest.of(Level.OVERWORLD, shipId));
                env.pumpTicks(3);
                MigrationResult blockedRes = packBlocked.getNow(null);
                assertNotNull(blockedRes);
                assertEquals(MigrationStatus.PACK_FORBIDDEN_BLOCK, blockedRes.status());
                assertEquals(shipId, blockedRes.primarySubLevelId());
                assertEquals(bedrockPos, blockedRes.blockingPos());
                assertNotNull(env.overworld.container.getSubLevel(shipId), "Blocked ship must remain live");

                // 2) Replace BEDROCK with STONE while leaving BEDROCK in the section palette -> pack must succeed
                chunk.getSections()[secIdx].setBlockState(6, 4, 7, Blocks.STONE.defaultBlockState(), false);
                chunk.getSections()[secIdx].recalcBlockCounts();
                assertTrue(chunk.getSections()[secIdx].maybeHas(s -> s.is(SableStructureTags.CANNOT_PACK)),
                        "Section palette should still retain stale BEDROCK entry");

                // 3) Connected child containing CANNOT_TELEPORT (OBSIDIAN) must block teleporting the root
                UUID childId = UUID.randomUUID();
                ServerSubLevel child = env.createPopulatedShip(
                        env.overworld, childId, 3, 2, 4, "TaggedChild",
                        new Vector3d(10.0, 80.0, 0.0), new Vector3d(), new Vector3d());
                ChunkPos childChunkPos = child.getPlot().toGlobal(new ChunkPos(0, 0));
                LevelChunk childChunk = child.getPlot().getChunk(new ChunkPos(0, 0));
                assertNotNull(childChunk);
                BlockPos obsidianPos = new BlockPos(childChunkPos.getMinBlockX() + 2, 64 + 3, childChunkPos.getMinBlockZ() + 5);
                childChunk.getSections()[secIdx].setBlockState(2, 3, 5, Blocks.OBSIDIAN.defaultBlockState(), false);
                childChunk.getSections()[secIdx].recalcBlockCounts();

                SableStructureApi.registerConnectivityContributor(new StructureConnectivityContributor() {
                    @Override public String modId() { return "test_tag_link"; }
                    @Override public void collectEdges(ServerLevel level, ServerSubLevel source, MigrationQuery query, EdgeSink sink) {
                        if (source.getUniqueId().equals(shipId)) {
                            sink.acceptSubLevel(childId, EdgeKind.RIGID_COMPONENT, 0L);
                        }
                    }
                });

                CompletableFuture<MigrationResult> tpBlocked = api.teleport(
                        TeleportRequest.of(Level.OVERWORLD, shipId, Level.OVERWORLD, new Vector3d(200.0, 90.0, 200.0)));
                env.pumpTicks(3);
                MigrationResult tpRes = tpBlocked.getNow(null);
                assertNotNull(tpRes);
                assertEquals(MigrationStatus.TELEPORT_FORBIDDEN_BLOCK, tpRes.status());
                assertEquals(childId, tpRes.primarySubLevelId());
                assertEquals(obsidianPos, tpRes.blockingPos());

                // 4) Pack the root alone (includeConnected=false) now that BEDROCK was removed -> succeeds despite stale palette
                CompletableFuture<MigrationResult> packOk = api.pack(
                        PackRequest.of(Level.OVERWORLD, shipId).withIncludeConnected(false));
                env.pumpTicks(3);
                MigrationResult packOkRes = packOk.getNow(null);
                assertNotNull(packOkRes);
                assertEquals(MigrationStatus.SUCCESS, packOkRes.status(), "Stale palette entry must not block packing");
                assertNotNull(packOkRes.archiveId());
            } finally {
                BuiltInRegistries.BLOCK.bindTags(Map.of());
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    static void runAirOnlyChunkAuxLightAndFailureRollbackE2E(Path worldRoot) throws Exception {
        try (var env = new E2EEnvironment(worldRoot)) {
            StructureMigrationEngine.onServerStarted(env.server);
            try {
                SableStructureApi api = SableStructureApi.get();
                UUID shipId = UUID.randomUUID();
                ServerSubLevel ship = env.createPopulatedShip(
                        env.overworld, shipId, 0, 0, 4, "AuxLightShip",
                        new Vector3d(10.0, 80.0, 10.0), new Vector3d(), new Vector3d());

                // Add an all-air chunk at local (1, 0) with no block entities, only an auxiliary light
                ChunkPos airLocal = new ChunkPos(1, 0);
                ChunkPos airGlobal = ship.getPlot().toGlobal(airLocal);
                Registry<Biome> biomeReg = env.registryAccess.registryOrThrow(Registries.BIOME);
                Holder<Biome> plains = biomeReg.getHolderOrThrow(Biomes.PLAINS);
                LevelChunkSection[] emptySections = new LevelChunkSection[env.overworld.getSectionsCount()];
                for (int i = 0; i < emptySections.length; i++) {
                    emptySections[i] = new LevelChunkSection(
                            new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES),
                            new PalettedContainer<>(biomeReg.asHolderIdMap(), plains, PalettedContainer.Strategy.SECTION_BIOMES));
                }
                LevelChunk airChunk = new LevelChunk(env.overworld, airGlobal, UpgradeData.EMPTY,
                        new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, emptySections, null, null);
                BlockPos srcLightPos = new BlockPos(airGlobal.getMinBlockX() + 3, 72, airGlobal.getMinBlockZ() + 5);
                var auxInitList = new net.minecraft.nbt.ListTag();
                var auxInitEntry = new CompoundTag();
                auxInitEntry.putLong("pos", srcLightPos.asLong());
                auxInitEntry.putByte("level", (byte) 12);
                auxInitList.add(auxInitEntry);
                airChunk.getAuxLightManager(airGlobal).deserializeNBT(env.registryAccess, auxInitList);
                ship.getPlot().addChunkHolder(airLocal, PlotChunkHolder.create(env.overworld, airGlobal, ship.getPlot().getLightEngine(), airChunk), true);

                // 1) Cross-dimension teleport must preserve the air-only chunk and its shifted aux light
                CompletableFuture<MigrationResult> tpFuture = api.teleport(
                        TeleportRequest.of(Level.OVERWORLD, shipId, Level.NETHER, new Vector3d(50.0, 80.0, 50.0)));
                env.pumpTicks(4);
                MigrationResult tpRes = tpFuture.getNow(null);
                assertNotNull(tpRes);
                assertEquals(MigrationStatus.SUCCESS, tpRes.status(), "teleport failed: " + tpRes.message());

                ServerSubLevel netherShip = (ServerSubLevel) env.nether.container.getSubLevel(shipId);
                assertNotNull(netherShip);
                LevelChunk netherAirChunk = netherShip.getPlot().getChunk(airLocal);
                assertNotNull(netherAirChunk, "Air-only chunk with aux light must survive cross-dim teleport");
                ChunkPos netherAirGlobal = netherShip.getPlot().toGlobal(airLocal);
                BlockPos netherLightPos = new BlockPos(netherAirGlobal.getMinBlockX() + 3, 72, netherAirGlobal.getMinBlockZ() + 5);
                assertEquals(12, netherAirChunk.getAuxLightManager(netherAirGlobal).getLightAt(netherLightPos));

                // 2) Pack -> Unpack back to Overworld must also preserve the air-only chunk and aux light
                CompletableFuture<MigrationResult> packFuture = api.pack(PackRequest.of(Level.NETHER, shipId));
                env.pumpTicks(4);
                MigrationResult packRes = packFuture.getNow(null);
                assertNotNull(packRes);
                assertEquals(MigrationStatus.SUCCESS, packRes.status(), "pack failed: " + packRes.message());
                assertNotNull(packRes.archiveId());

                CompletableFuture<MigrationResult> unpackFuture = api.unpack(
                        UnpackRequest.of(packRes.archiveId(), Level.OVERWORLD, new Vector3d(20.0, 80.0, 20.0)));
                env.pumpTicks(4);
                MigrationResult unpackRes = unpackFuture.getNow(null);
                assertNotNull(unpackRes);
                assertEquals(MigrationStatus.SUCCESS, unpackRes.status(), "unpack failed: " + unpackRes.message());

                ServerSubLevel unpackedShip = (ServerSubLevel) env.overworld.container.getSubLevel(shipId);
                assertNotNull(unpackedShip);
                LevelChunk unpackedAirChunk = unpackedShip.getPlot().getChunk(airLocal);
                assertNotNull(unpackedAirChunk, "Air-only chunk with aux light must survive pack/unpack");
                ChunkPos unpackedAirGlobal = unpackedShip.getPlot().toGlobal(airLocal);
                BlockPos unpackedLightPos = new BlockPos(unpackedAirGlobal.getMinBlockX() + 3, 72, unpackedAirGlobal.getMinBlockZ() + 5);
                assertEquals(12, unpackedAirChunk.getAuxLightManager(unpackedAirGlobal).getLightAt(unpackedLightPos));

                // 3) Failing attachment serialization must abort migration and keep source ship intact
                UUID failShipId = UUID.randomUUID();
                ServerSubLevel failShip = env.createPopulatedShip(
                        env.overworld, failShipId, 5, 5, 4, "FailingAttachmentShip",
                        new Vector3d(30.0, 80.0, 30.0), new Vector3d(), new Vector3d());
                ChunkPos badLocal = new ChunkPos(2, 0);
                ChunkPos badGlobal = failShip.getPlot().toGlobal(badLocal);
                LevelChunkSection[] badSections = new LevelChunkSection[env.overworld.getSectionsCount()];
                for (int i = 0; i < badSections.length; i++) {
                    badSections[i] = new LevelChunkSection(
                            new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES),
                            new PalettedContainer<>(biomeReg.asHolderIdMap(), plains, PalettedContainer.Strategy.SECTION_BIOMES));
                }
                LevelChunk throwingChunk = new LevelChunk(env.overworld, badGlobal, UpgradeData.EMPTY,
                        new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, badSections, null, null) {
                    @Override
                    public net.neoforged.neoforge.common.world.LevelChunkAuxiliaryLightManager getAuxLightManager(ChunkPos pos) {
                        throw new IllegalStateException("Simulated aux-light/attachment serialization failure");
                    }
                };
                failShip.getPlot().addChunkHolder(badLocal, PlotChunkHolder.create(env.overworld, badGlobal, failShip.getPlot().getLightEngine(), throwingChunk), true);

                CompletableFuture<MigrationResult> failPack = api.pack(PackRequest.of(Level.OVERWORLD, failShipId));
                env.pumpTicks(4);
                MigrationResult failRes = failPack.getNow(null);
                assertNotNull(failRes);
                assertFalse(failRes.isSuccess(), "Attachment capture failure must fail migration instead of silently committing");
                assertNotNull(env.overworld.container.getSubLevel(failShipId), "Source ship must remain live after attachment failure");
            } finally {
                StructureMigrationEngine.onServerStopping(env.server);
                StructureMigrationEngine.onServerStopped(env.server);
            }
        }
    }

    private static final AtomicInteger NEXT_ENTITY_ID = new AtomicInteger(1);

    private static Entity createBareEntity(
            ServerLevel level,
            net.minecraft.world.entity.EntityType<?> type,
            double x,
            double y,
            double z
    ) throws Exception {
        Entity e = HoldingFixture.bare(net.minecraft.world.entity.vehicle.Minecart.class);
        HoldingFixture.set(Entity.class, e, "id", NEXT_ENTITY_ID.getAndIncrement());
        HoldingFixture.set(Entity.class, e, "type", type);
        HoldingFixture.set(Entity.class, e, "level", level);
        HoldingFixture.set(Entity.class, e, "uuid", UUID.randomUUID());
        HoldingFixture.set(Entity.class, e, "position", new Vec3(x, y, z));
        HoldingFixture.set(Entity.class, e, "bb", new AABB(x - 0.4, y, z - 0.4, x + 0.4, y + 1.8, z + 0.4));
        HoldingFixture.set(Entity.class, e, "dimensions", net.minecraft.world.entity.EntityDimensions.scalable(0.8f, 1.8f));
        HoldingFixture.set(Entity.class, e, "deltaMovement", Vec3.ZERO);
        HoldingFixture.set(Entity.class, e, "passengers", com.google.common.collect.ImmutableList.of());
        return e;
    }

    // -------------------------------------------------------------------------
    // Helpers & Woven Test Harness
    // -------------------------------------------------------------------------

    private static Path dirPathVault(Path root) { return root.resolve("sable_vault"); }

    private static void placeBlockWithCustomChest(
            E2ELevel level,
            ServerSubLevel ship,
            BlockPos chestPos,
            BlockPos linkedTargetPos
    ) {
        ChunkPos globalChunkPos = new ChunkPos(chestPos);
        LevelChunk chunk = ship.getPlot().getChunk(ship.getPlot().toLocal(globalChunkPos));
        assertNotNull(chunk);
        int idx = level.getSectionIndex(chestPos.getY());
        chunk.getSections()[idx].setBlockState(
                chestPos.getX() & 15, chestPos.getY() & 15, chestPos.getZ() & 15,
                Blocks.CHEST.defaultBlockState(), false);
        chunk.getSections()[idx].recalcBlockCounts();

        ChestBlockEntity chest = new ChestBlockEntity(chestPos, Blocks.CHEST.defaultBlockState());
        var compass = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COMPASS);
        var customTag = new CompoundTag();
        customTag.putLong("LinkedTargetPos", linkedTargetPos.asLong());
        compass.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA,
                net.minecraft.world.item.component.CustomData.of(customTag));
        chest.setItem(0, compass);
        chunk.setBlockEntity(chest);
    }

    private static StructureArchiveCodec.StructureArchive dummyArchive(UUID archiveId, UUID subId) {
        var poseTag = dev.ryanhcode.sable.util.SableNBTUtils.writePose3d(new Pose3d());
        var boundsTag = new CompoundTag();
        boundsTag.putInt("minX", 0); boundsTag.putInt("minY", 0); boundsTag.putInt("minZ", 0);
        boundsTag.putInt("maxX", 1); boundsTag.putInt("maxY", 1); boundsTag.putInt("maxZ", 1);
        var sub = new StructureArchiveCodec.ArchivedSubLevel(
                subId, new StructureArchiveCodec.ArchivedPlotOrigin(0, 0, 0), 0, 1, "Dummy",
                poseTag, boundsTag, null, null, null, List.of(subId), List.of(), List.of(), new CompoundTag());
        return new StructureArchiveCodec.StructureArchive(
                archiveId, subId, System.currentTimeMillis(), "Dummy", 1, Level.OVERWORLD.location().toString(), List.of(sub));
    }

    private static final class E2EEnvironment implements AutoCloseable {
        final Path rootDir;
        final RegistryAccess.Frozen registryAccess;
        final E2EServer server;
        final E2ELevel overworld;
        final E2ELevel nether;

        E2EEnvironment(Path rootDir) throws Exception {
            this.rootDir = rootDir;
            configureSableConfig();
            this.registryAccess = buildRegistryAccess();
            this.server = HoldingFixture.bare(E2EServer.class);
            this.server.rootDir = rootDir;
            this.server.levels = new LinkedHashMap<>();
            HoldingFixture.set(MinecraftServer.class, this.server, "levels", this.server.levels);

            this.overworld = createLevel(rootDir.resolve("overworld"), Level.OVERWORLD, -64, 384);
            this.nether = createLevel(rootDir.resolve("nether"), Level.NETHER, 0, 256);
            this.server.levels.put(Level.OVERWORLD, this.overworld);
            this.server.levels.put(Level.NETHER, this.nether);
        }

        private E2ELevel createLevel(Path dimDir, ResourceKey<Level> key, int minY, int height) throws Exception {
            Files.createDirectories(dimDir);
            E2ELevel level = HoldingFixture.bare(E2ELevel.class);
            level.dimKey = key;
            level.minY = minY;
            level.height = height;
            level.server = this.server;
            level.registryAccess = this.registryAccess;
            level.worldBorder = new WorldBorder();
            level.players = new ArrayList<>();
            level.worldEntities = new ArrayList<>();
            level.destinationTicking = true;
            level.storage = new SubLevelStorage(dimDir);
            level.cache = HoldingFixture.bare(E2ECache.class);
            level.cache.saved = new DimensionDataStorage(dimDir.toFile(), null, this.registryAccess);
            level.cache.chunkMap = HoldingFixture.bare(TestChunkMap.class);
            var dm = HoldingFixture.bare(TestDistanceManager.class);
            ((TestChunkMap) level.cache.chunkMap).dm = dm;
            HoldingFixture.set(ChunkMap.class, level.cache.chunkMap, "updatingChunkMap", new Long2ObjectLinkedOpenHashMap<>());
            HoldingFixture.set(ChunkMap.class, level.cache.chunkMap, "visibleChunkMap", new Long2ObjectLinkedOpenHashMap<>());
            HoldingFixture.set(ServerChunkCache.class, level.cache, "chunkMap", level.cache.chunkMap);
            HoldingFixture.set(ServerChunkCache.class, level.cache, "distanceManager", dm);
            level.entityManager = HoldingFixture.bare(E2EEntityManager.class);
            HoldingFixture.set(ServerLevel.class, level, "entityManager", level.entityManager);
            level.lightEngine = HoldingFixture.bare(E2ELightEngine.class);

            // Origin (10000, 10000) matching real Sable 2.0.6
            level.container = new TestContainer(level, 7, 7, 10000, 10000);
            level.pipeline = new RecordingPhysicsPipeline();
            SubLevelPhysicsSystem physicsSystem = HoldingFixture.bare(SubLevelPhysicsSystem.class);
            HoldingFixture.set(SubLevelPhysicsSystem.class, physicsSystem, "level", level);
            HoldingFixture.set(SubLevelPhysicsSystem.class, physicsSystem, "pipeline", level.pipeline);
            HoldingFixture.set(SubLevelPhysicsSystem.class, physicsSystem, "ticketManager", new TestTicketManager());
            level.container.takePhysicsSystem(physicsSystem);

            level.map = createHoldingMap(level, level.container, level.storage);
            HoldingFixture.set(ServerSubLevelContainer.class, level.container, "holdingChunkMap", level.map);
            return level;
        }

        ServerSubLevel createPopulatedShip(
                E2ELevel level,
                UUID uuid,
                int relPlotX,
                int relPlotZ,
                int absSectionY,
                String name,
                Vector3d worldPos,
                Vector3d linVel,
                Vector3d angVel
        ) {
            Pose3d pose = new Pose3d();
            pose.position().set(worldPos);
            ServerSubLevel sub = (ServerSubLevel) level.container.allocateSubLevel(uuid, relPlotX, relPlotZ, pose);
            sub.setName(name);
            ServerLevelPlot plot = sub.getPlot();
            ChunkPos localPos = new ChunkPos(0, 0);
            ChunkPos globalPos = plot.toGlobal(localPos);

            Registry<Biome> biomeReg = registryAccess.registryOrThrow(Registries.BIOME);
            Holder<Biome> plains = biomeReg.getHolderOrThrow(Biomes.PLAINS);
            LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
            for (int i = 0; i < sections.length; i++) {
                sections[i] = new LevelChunkSection(
                        new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES),
                        new PalettedContainer<>(biomeReg.asHolderIdMap(), plains, PalettedContainer.Strategy.SECTION_BIOMES));
            }
            int secIdx = absSectionY - level.getMinSection();
            sections[secIdx].setBlockState(4, 4, 4, Blocks.STONE.defaultBlockState(), false);
            sections[secIdx].setBlockState(5, 4, 4, Blocks.STONE.defaultBlockState(), false);
            sections[secIdx].recalcBlockCounts();

            LevelChunk chunk = new LevelChunk(level, globalPos, UpgradeData.EMPTY,
                    new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, sections, null, null);
            PlotChunkHolder holder = PlotChunkHolder.create(level, globalPos, plot.getLightEngine(), chunk);
            plot.addChunkHolder(localPos, holder, true);
            plot.updateBoundingBox();
            sub.buildMassTracker();
            sub.updateMergedMassData(1.0f);
            Vector3dc com = sub.getSelfMassTracker().getCenterOfMass();
            sub.logicalPose().rotationPoint().set(com);
            sub.logicalPose().position().set(worldPos);
            sub.updateLastPose();
            sub.updateBoundingBox();
            sub.forceUpdateGlobalBounds();
            level.pipeline.linearVelocities.put(uuid, new Vector3d(linVel));
            level.pipeline.angularVelocities.put(uuid, new Vector3d(angVel));
            return sub;
        }

        void pumpTicks(int count) {
            for (int i = 0; i < count; i++) {
                StructureMigrationEngine.onServerPostTick();
            }
        }

        @Override
        public void close() throws Exception {
            overworld.storage.close();
            nether.storage.close();
        }

        private static SubLevelHoldingChunkMap createHoldingMap(
                ServerLevel level, ServerSubLevelContainer container, SubLevelStorage storage
        ) throws Exception {
            SubLevelHoldingChunkMap map = HoldingFixture.bare(SubLevelHoldingChunkMap.class);
            for (Field field : SubLevelHoldingChunkMap.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                Class<?> type = field.getType();
                if (type.getSimpleName().equals("HoldingMapEngine")) continue;
                Object value;
                if (type == ServerLevel.class) value = level;
                else if (type == ServerSubLevelContainer.class) value = container;
                else if (type == SubLevelStorage.class) value = storage;
                else if (type == Object2ObjectMap.class) value = new Object2ObjectOpenHashMap<>();
                else if (type == Long2ObjectMap.class) value = new Long2ObjectOpenHashMap<>();
                else if (type == LongSet.class) value = new LongOpenHashSet();
                else if (Set.class.isAssignableFrom(type)) value = new ObjectOpenHashSet<>();
                else value = type.getConstructor().newInstance();
                field.setAccessible(true);
                field.set(map, value);
            }
            return map;
        }

        private static void configureSableConfig() throws Exception {
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.SUB_LEVEL_REMOVE_MIN, "cachedValue", -1024.0);
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.SUB_LEVEL_REMOVE_MAX, "cachedValue", 2048.0);
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.VELOCITY_RETAINED_ON_LOAD, "cachedValue", 0.25);
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.SUB_LEVELS_WITH_PLAYERS_CANNOT_UNLOAD, "cachedValue", false);
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.VERBOSE_SERIALIZATION_LOGGING, "cachedValue", false);
            HoldingFixture.set(ModConfigSpec.ConfigValue.class, SableConfig.SUB_LEVEL_SAVING_LOG_MESSAGE, "cachedValue", false);
        }

        private static RegistryAccess.Frozen buildRegistryAccess() {
            var biomeReg = new MappedRegistry<>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
            Biome plains = new Biome.BiomeBuilder()
                    .hasPrecipitation(false)
                    .temperature(0.8f)
                    .downfall(0.4f)
                    .specialEffects(new BiomeSpecialEffects.Builder()
                            .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                    .mobSpawnSettings(MobSpawnSettings.EMPTY)
                    .generationSettings(BiomeGenerationSettings.EMPTY)
                    .build();
            biomeReg.register(Biomes.PLAINS, plains, RegistrationInfo.BUILT_IN);
            biomeReg.freeze();
            return new RegistryAccess.ImmutableRegistryAccess(List.of(biomeReg)).freeze();
        }
    }

    private static final class E2EServer extends MinecraftServer {
        Path rootDir;
        Map<ResourceKey<Level>, ServerLevel> levels;

        private E2EServer() { super(null, null, null, null, null, null, null, null); }
        @Override public Path getWorldPath(LevelResource resource) { return rootDir; }
        @Override public ServerLevel getLevel(ResourceKey<Level> key) { return levels.get(key); }
        @Override public Iterable<ServerLevel> getAllLevels() { return levels.values(); }
        @Override public void execute(Runnable runnable) { runnable.run(); }
        @Override protected boolean initServer() { return true; }
        @Override public int getOperatorUserPermissionLevel() { return 4; }
        @Override public int getFunctionCompilationLevel() { return 4; }
        @Override public boolean shouldRconBroadcast() { return false; }
        @Override public net.minecraft.SystemReport fillServerSystemReport(net.minecraft.SystemReport report) { return report; }
        @Override public boolean isDedicatedServer() { return true; }
        @Override public int getRateLimitPacketsPerSecond() { return 0; }
        @Override public boolean isEpollEnabled() { return false; }
        @Override public boolean isCommandBlockEnabled() { return false; }
        @Override public boolean isPublished() { return false; }
        @Override public boolean shouldInformAdmins() { return false; }
        @Override public boolean isSingleplayerOwner(com.mojang.authlib.GameProfile profile) { return false; }
        @Override public boolean isTickTimeLoggingEnabled() { return false; }
        @Override public net.minecraft.util.debugchart.SampleLogger getTickTimeLogger() { return null; }
    }

    private static final class E2ELevel extends ServerLevel implements SubLevelContainerHolder {
        ResourceKey<Level> dimKey;
        int minY;
        int height;
        E2EServer server;
        RegistryAccess.Frozen registryAccess;
        WorldBorder worldBorder;
        List<ServerPlayer> players;
        List<Entity> worldEntities;
        boolean destinationTicking;
        int startedTickingChunks;
        SubLevelStorage storage;
        E2ECache cache;
        E2EEntityManager entityManager;
        E2ELightEngine lightEngine;
        ServerSubLevelContainer container;
        SubLevelHoldingChunkMap map;
        RecordingPhysicsPipeline pipeline;
        long gameTime;

        private E2ELevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return dimKey; }
        @Override public int getMinBuildHeight() { return minY; }
        @Override public int getHeight() { return height; }
        @Override public MinecraftServer getServer() { return server; }
        @Override public RegistryAccess registryAccess() { return registryAccess; }
        @Override public WorldBorder getWorldBorder() { return worldBorder; }
        @Override public ServerChunkCache getChunkSource() { return cache; }
        @Override public DimensionDataStorage getDataStorage() { return cache.saved; }
        @Override public LevelLightEngine getLightEngine() { return lightEngine; }
        @Override public ServerSubLevelContainer sable$getPlotContainer() { return container; }
        @Override public List<ServerPlayer> players() { return players; }
        @Override public long getGameTime() { return gameTime; }
        @Override public boolean areEntitiesLoaded(long chunkKey) { return true; }
        @Override public boolean isPositionEntityTicking(BlockPos pos) { return destinationTicking; }
        @Override public void startTickingChunk(LevelChunk chunk) { startedTickingChunks++; }
        @Override public List<Entity> getEntities(Entity except, AABB area, Predicate<? super Entity> predicate) {
            var out = new ArrayList<Entity>();
            for (Entity e : worldEntities) {
                if (e != except && e.getBoundingBox().intersects(area) && predicate.test(e)) {
                    out.add(e);
                }
            }
            return out;
        }
        @Override public Entity getEntity(UUID uuid) {
            for (Entity e : worldEntities) {
                if (e.getUUID().equals(uuid)) {
                    return e;
                }
            }
            return null;
        }
        @Override public boolean addFreshEntity(Entity entity) {
            if (!worldEntities.contains(entity)) {
                worldEntities.add(entity);
            }
            return true;
        }
        @Override public void invalidateCapabilities(BlockPos pos) {}
        @Override public LevelChunk getChunkAt(BlockPos pos) {
            ChunkPos cp = new ChunkPos(pos);
            return container.getChunk(cp);
        }

        void clearInMemoryHoldingChunks() throws Exception {
            Field all = SubLevelHoldingChunkMap.class.getDeclaredField("allHoldingSubLevels");
            all.setAccessible(true);
            ((Map<?, ?>) all.get(map)).clear();
            Field loaded = SubLevelHoldingChunkMap.class.getDeclaredField("loadedHoldingChunks");
            loaded.setAccessible(true);
            ((Map<?, ?>) loaded.get(map)).clear();
        }
    }

    private static final class E2ECache extends ServerChunkCache {
        DimensionDataStorage saved;
        ChunkMap chunkMap;
        private E2ECache() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public DimensionDataStorage getDataStorage() { return saved; }
        @Override public <T> void addRegionTicket(TicketType<T> type, ChunkPos pos, int radius, T key) {}
        @Override public <T> void removeRegionTicket(TicketType<T> type, ChunkPos pos, int radius, T key) {}
    }

    private static final class E2EEntityManager extends PersistentEntitySectionManager<Entity> {
        private E2EEntityManager() { super(Entity.class, null, null); }
        @Override public void updateChunkStatus(ChunkPos pos, net.minecraft.world.level.entity.Visibility visibility) {}
    }

    private static final class E2ELightEngine extends LevelLightEngine {
        private E2ELightEngine() { super(null, false, false); }
        @Override public void setLightEnabled(ChunkPos pos, boolean enabled) {}
        @Override public void propagateLightSources(ChunkPos pos) {}
        @Override public void updateSectionStatus(net.minecraft.core.SectionPos pos, boolean isEmpty) {}
    }

    private static final class TestChunkMap extends ChunkMap {
        TestDistanceManager dm;
        private TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return dm; }
    }

    private static final class TestDistanceManager extends net.minecraft.server.level.DistanceManager {
        private TestDistanceManager() { super(null, null); }
        @Override public boolean inBlockTickingRange(long chunkPos) { return false; }
        @Override protected boolean isChunkToRemove(long chunkPos) { return false; }
        @Override protected net.minecraft.server.level.ChunkHolder getChunk(long chunkPos) { return null; }
        @Override protected net.minecraft.server.level.ChunkHolder updateChunkScheduling(long chunkPos, int newLevel, net.minecraft.server.level.ChunkHolder holder, int oldLevel) { return holder; }
    }

    private static final class RecordingPhysicsPipeline implements PhysicsPipeline {
        final AtomicInteger nextId = new AtomicInteger(1);
        final Map<UUID, Vector3d> linearVelocities = new HashMap<>();
        final Map<UUID, Vector3d> angularVelocities = new HashMap<>();
        final Set<UUID> statsChangedIds = new ObjectOpenHashSet<>();
        int addedSections;

        @Override public void init(Vector3dc gravity, double step) {}
        @Override public void dispose() {}
        @Override public void prePhysicsTicks() {}
        @Override public void physicsTick(double dt) {}
        @Override public void postPhysicsTicks() {}
        @Override public void tick() {}
        @Override public void add(ServerSubLevel sub, Pose3dc pose) {}
        @Override public void remove(ServerSubLevel sub) {
            linearVelocities.remove(sub.getUniqueId());
            angularVelocities.remove(sub.getUniqueId());
        }
        @Override public void add(KinematicContraption contraption) {}
        @Override public void remove(KinematicContraption contraption) {}
        @Override public Pose3d readPose(ServerSubLevel sub, Pose3d out) { return out.set(sub.logicalPose()); }
        @Override public RopeHandle addRope(RopePhysicsObject rope) { return null; }
        @Override public BoxHandle addBox(BoxPhysicsObject box) { return null; }
        @Override public void handleChunkSectionAddition(LevelChunkSection section, int x, int y, int z, boolean immediate) {
            addedSections++;
        }
        @Override public void handleChunkSectionRemoval(int x, int y, int z) {}
        @Override public void handleBlockChange(net.minecraft.core.SectionPos sp, LevelChunkSection sec, int x, int y, int z, BlockState oldS, BlockState newS) {}
        @Override public void onStatsChanged(ServerSubLevel sub) { statsChangedIds.add(sub.getUniqueId()); }
        @Override public void teleport(PhysicsPipelineBody body, Vector3dc pos, Quaterniondc ori) {}
        @Override public void applyImpulse(PhysicsPipelineBody body, Vector3dc imp, Vector3dc pos) {}
        @Override public void applyLinearAndAngularImpulse(PhysicsPipelineBody body, Vector3dc lin, Vector3dc ang, boolean wake) {}
        @Override public void resetVelocity(PhysicsPipelineBody body) {
            if (body instanceof ServerSubLevel sub) {
                linearVelocities.put(sub.getUniqueId(), new Vector3d());
                angularVelocities.put(sub.getUniqueId(), new Vector3d());
            }
        }
        @Override public void addLinearAndAngularVelocity(PhysicsPipelineBody body, Vector3dc lin, Vector3dc ang) {
            if (body instanceof ServerSubLevel sub) {
                linearVelocities.computeIfAbsent(sub.getUniqueId(), k -> new Vector3d()).add(lin);
                angularVelocities.computeIfAbsent(sub.getUniqueId(), k -> new Vector3d()).add(ang);
            }
        }
        @Override public Vector3d getLinearVelocity(PhysicsPipelineBody body, Vector3d out) {
            if (body instanceof ServerSubLevel sub) {
                Vector3d v = linearVelocities.get(sub.getUniqueId());
                if (v != null) return out.set(v);
            }
            return out.zero();
        }
        @Override public Vector3d getAngularVelocity(PhysicsPipelineBody body, Vector3d out) {
            if (body instanceof ServerSubLevel sub) {
                Vector3d v = angularVelocities.get(sub.getUniqueId());
                if (v != null) return out.set(v);
            }
            return out.zero();
        }
        @Override public void wakeUp(PhysicsPipelineBody body) {}
        @Override public <T extends PhysicsConstraintHandle> T addConstraint(PhysicsPipelineBody b1, PhysicsPipelineBody b2, PhysicsConstraintConfiguration<T> cfg) { return null; }
        @Override public int getNextRuntimeID() { return nextId.getAndIncrement(); }
    }

    private static final class TestTicketManager extends PhysicsChunkTicketManager {
        int addedTickets;
        @Override public void addTicketForSection(ServerLevel level, net.minecraft.core.SectionPos sectionPos) {
            addedTickets++;
        }
    }

    private static final class TestContainer extends ServerSubLevelContainer {
        boolean refuseRemoval;
        boolean throwOnRemoval;
        boolean failOnce;

        @Override
        public void removeSubLevel(int x, int z, dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason reason) {
            if (failOnce) {
                failOnce = false;
                throw new IllegalStateException("Transient source removal failure");
            }
            if (refuseRemoval) {
                if (throwOnRemoval) throw new IllegalStateException("Injected source removal failure");
                return;
            }
            super.removeSubLevel(x, z, reason);
        }

        TestContainer(ServerLevel level, int logSide, int logPlot, int originX, int originZ) {
            super(level, logSide, logPlot, originX, originZ);
        }

        @Override
        protected SubLevel createSubLevel(int plotX, int plotZ, Pose3d pose, UUID id) {
            TestShip ship = HoldingFixture.bare(TestShip.class);
            ship.world = (E2ELevel) getLevel();
            ship.poseRef = new Pose3d(pose);
            ship.lastPoseRef = new Pose3d(pose);
            ship.boundsRef = new BoundingBox3d(pose.position().x() - 2, pose.position().y() - 2, pose.position().z() - 2,
                    pose.position().x() + 2, pose.position().y() + 2, pose.position().z() + 2);
            ship.plot = HoldingFixture.bare(TestPlot.class);
            ship.plot.init(this, plotX, plotZ, getLogPlotSize(), ship);
            ship.heatMap = HoldingFixture.bare(TestHeatMapManager.class);
            ship.floatingController = HoldingFixture.bare(TestFloatingBlockController.class);
            ship.massTracker = new TestMassTracker(ship.plot);
            try {
                HoldingFixture.set(SubLevel.class, ship, "level", ship.world);
                HoldingFixture.set(SubLevel.class, ship, "pose", ship.poseRef);
                HoldingFixture.set(SubLevel.class, ship, "lastPose", ship.lastPoseRef);
                HoldingFixture.set(SubLevel.class, ship, "globalBounds", ship.boundsRef);
                HoldingFixture.set(SubLevel.class, ship, "plot", ship.plot);
                HoldingFixture.set(SubLevel.class, ship, "uniqueId", id);
                HoldingFixture.set(ServerSubLevel.class, ship, "trackingPlayers", new ObjectOpenHashSet<>());
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
            return ship;
        }
    }

    private static final class TestShip extends ServerSubLevel {
        E2ELevel world;
        TestPlot plot;
        Pose3d poseRef;
        Pose3d lastPoseRef;
        BoundingBox3d boundsRef;
        TestHeatMapManager heatMap;
        TestFloatingBlockController floatingController;
        TestMassTracker massTracker;
        boolean removed;

        private TestShip() { super(null, 0, 0, null); }
        @Override public ServerLevel getLevel() { return world; }
        @Override public ServerLevelPlot getPlot() { return plot; }
        @Override public Pose3d logicalPose() { return poseRef; }
        @Override public Pose3dc lastPose() { return lastPoseRef; }
        @Override public BoundingBox3dc boundingBox() { return boundsRef; }
        @Override public SubLevelHeatMapManager getHeatMapManager() { return heatMap; }
        @Override public FloatingBlockController getFloatingBlockController() { return floatingController; }
        @Override public MassTracker getSelfMassTracker() { return massTracker; }
        @Override public void buildMassTracker() { massTracker.recompute(); }
        @Override public void updateMergedMassData(float partialTick) { massTracker.recompute(); }
        @Override public void updateLastPose() { lastPoseRef.set(poseRef); }
        @Override public void updateBoundingBox() {
            BoundingBox3ic b = plot.getBoundingBox();
            if (b != null) {
                Vector3d c = new Vector3d((b.minX() + b.maxX() + 1.0) * 0.5, (b.minY() + b.maxY() + 1.0) * 0.5, (b.minZ() + b.maxZ() + 1.0) * 0.5);
                poseRef.transformPosition(c);
                boundsRef.set(c.x - 4, c.y - 4, c.z - 4, c.x + 4, c.y + 4, c.z + 4);
            }
        }
        @Override public void forceUpdateGlobalBounds() { updateBoundingBox(); }
        @Override public void deleteAllEntities() {}
        @Override public void onRemove() { removed = true; markRemoved(); }
        @Override public boolean isRemoved() { return removed; }
    }

    private static final class TestPlot extends ServerLevelPlot {
        List<PlotChunkHolder> holders;
        Map<Long, PlotChunkHolder> byGlobal;
        int blockChangesRegistered;
        TestShip owner;
        int minChunkX;
        int minChunkZ;

        private TestPlot() { super(null, 0, 0, 0, null); }

        void init(SubLevelContainer container, int plotX, int plotZ, int logSize, TestShip ship) {
            this.holders = new ArrayList<>();
            this.byGlobal = new HashMap<>();
            this.owner = ship;
            int plotChunkSpan = 1 << logSize;
            this.minChunkX = plotX * plotChunkSpan;
            this.minChunkZ = plotZ * plotChunkSpan;
            try {
                HoldingFixture.set(LevelPlot.class, this, "plotPos", new ChunkPos(plotX, plotZ));
                HoldingFixture.set(LevelPlot.class, this, "container", container);
                HoldingFixture.set(LevelPlot.class, this, "logSize", logSize);
                HoldingFixture.set(LevelPlot.class, this, "subLevel", ship);
                HoldingFixture.set(LevelPlot.class, this, "chunks", new PlotChunkHolder[plotChunkSpan * plotChunkSpan]);
                HoldingFixture.set(LevelPlot.class, this, "loadedChunks", holders);
                HoldingFixture.set(LevelPlot.class, this, "localBounds", new BoundingBox3i(
                        minChunkX << 4, 0, minChunkZ << 4, (minChunkX << 4) + 15, 15, (minChunkZ << 4) + 15));
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        }

        @Override public ServerSubLevel getSubLevel() { return owner; }
        @Override public LevelLightEngine getLightEngine() { return owner.world.lightEngine; }
        @Override public ChunkPos toGlobal(ChunkPos local) { return new ChunkPos(minChunkX + local.x, minChunkZ + local.z); }
        @Override public ChunkPos toLocal(ChunkPos global) { return new ChunkPos(global.x - minChunkX, global.z - minChunkZ); }
        @Override public BlockPos getCenterBlock() { return new BlockPos((minChunkX << 4) + 8, 64, (minChunkZ << 4) + 8); }
        @Override public ChunkPos getChunkMin() { return new ChunkPos(minChunkX, minChunkZ); }
        @Override public ChunkPos getChunkMax() { return new ChunkPos(minChunkX + 127, minChunkZ + 127); }
        @Override public boolean contains(Vec3 pos) {
            return pos.x >= getChunkMin().getMinBlockX() && pos.x <= getChunkMax().getMaxBlockX() + 1
                    && pos.z >= getChunkMin().getMinBlockZ() && pos.z <= getChunkMax().getMaxBlockZ() + 1;
        }
        @Override public java.util.Collection<PlotChunkHolder> getLoadedChunks() { return holders; }
        @Override public Iterable<BlockEntitySubLevelActor> getBlockEntityActors() { return List.of(); }

        @Override
        public void addChunkHolder(ChunkPos localPos, PlotChunkHolder holder, boolean light) {
            byGlobal.put(localPos.toLong(), holder);
            holders.add(holder);
            try {
                var f = LevelPlot.class.getDeclaredField("chunks");
                f.setAccessible(true);
                PlotChunkHolder[] arr = (PlotChunkHolder[]) f.get(this);
                int idx = localPos.x + (localPos.z << logSize);
                if (idx >= 0 && idx < arr.length) {
                    arr[idx] = holder;
                }
            } catch (ReflectiveOperationException ex) {
                throw new AssertionError(ex);
            }
        }

        @Override public PlotChunkHolder getChunkHolder(ChunkPos localPos) {
            return byGlobal.get(localPos.toLong());
        }

        @Override public LevelChunk getChunk(ChunkPos localPos) {
            PlotChunkHolder h = byGlobal.get(localPos.toLong());
            return h == null ? null : h.getChunk();
        }

        @Override public void onBlockChange(BlockPos pos, BlockState state) {
            blockChangesRegistered++;
        }

        @Override
        public void updateBoundingBox() {
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (PlotChunkHolder holder : holders) {
                LevelChunk c = holder.getChunk();
                if (c == null) continue;
                int bx0 = c.getPos().getMinBlockX();
                int bz0 = c.getPos().getMinBlockZ();
                int minSec = c.getMinSection();
                LevelChunkSection[] secs = c.getSections();
                for (int i = 0; i < secs.length; i++) {
                    if (secs[i] == null || secs[i].hasOnlyAir()) continue;
                    int by0 = (minSec + i) << 4;
                    for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                        if (!secs[i].getBlockState(x, y, z).isAir()) {
                            minX = Math.min(minX, bx0 + x); maxX = Math.max(maxX, bx0 + x);
                            minY = Math.min(minY, by0 + y); maxY = Math.max(maxY, by0 + y);
                            minZ = Math.min(minZ, bz0 + z); maxZ = Math.max(maxZ, bz0 + z);
                        }
                    }
                }
            }
            if (minX <= maxX) {
                setBoundingBox(new BoundingBox3i(minX, minY, minZ, maxX, maxY, maxZ));
            }
        }

        @Override
        public CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            tag.putInt("plot_x", plotPos.x - container.getOrigin().x);
            tag.putInt("plot_z", plotPos.z - container.getOrigin().y);
            tag.putInt("log_size", logSize);
            tag.putInt("data_version", 1);
            CompoundTag chunks = new CompoundTag();
            for (PlotChunkHolder h : holders) {
                LevelChunk c = h.getChunk();
                if (c == null) continue;
                ChunkPos local = toLocal(c.getPos());
                CompoundTag ct = new CompoundTag();
                CompoundTag secs = new CompoundTag();
                int minSec = c.getMinSection();
                for (int i = 0; i < c.getSections().length; i++) {
                    LevelChunkSection sec = c.getSections()[i];
                    if (sec == null || sec.hasOnlyAir()) continue;
                    CompoundTag st = new CompoundTag();
                    st.put("block_states", PalettedContainer.codecRW(
                            Block.BLOCK_STATE_REGISTRY, BlockState.CODEC,
                            PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState())
                            .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, sec.getStates()).getOrThrow());
                    secs.put(Integer.toString(minSec + i), st);
                }
                ct.put("sections", secs);
                chunks.put(Long.toString(local.toLong()), ct);
            }
            tag.put("chunks", chunks);
            return tag;
        }

        @Override
        public void load(CompoundTag tag) {
            CompoundTag chunks = tag.getCompound("chunks");
            Registry<Biome> biomeReg = owner.world.registryAccess().registryOrThrow(Registries.BIOME);
            Holder<Biome> plains = biomeReg.getHolderOrThrow(Biomes.PLAINS);
            for (String key : chunks.getAllKeys()) {
                ChunkPos local = new ChunkPos(Long.parseLong(key));
                ChunkPos global = toGlobal(local);
                CompoundTag ct = chunks.getCompound(key);
                CompoundTag secsTag = ct.getCompound("sections");
                LevelChunkSection[] sections = new LevelChunkSection[owner.world.getSectionsCount()];
                for (int i = 0; i < sections.length; i++) {
                    sections[i] = new LevelChunkSection(
                            new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES),
                            new PalettedContainer<>(biomeReg.asHolderIdMap(), plains, PalettedContainer.Strategy.SECTION_BIOMES));
                }
                for (String yStr : secsTag.getAllKeys()) {
                    int absY = Integer.parseInt(yStr);
                    int idx = absY - owner.world.getMinSection();
                    PalettedContainer<BlockState> states = PalettedContainer.codecRW(
                            Block.BLOCK_STATE_REGISTRY, BlockState.CODEC,
                            PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState())
                            .parse(net.minecraft.nbt.NbtOps.INSTANCE, secsTag.getCompound(yStr).get("block_states")).getOrThrow();
                    sections[idx] = new LevelChunkSection(states,
                            new PalettedContainer<>(biomeReg.asHolderIdMap(), plains, PalettedContainer.Strategy.SECTION_BIOMES));
                    sections[idx].recalcBlockCounts();
                }
                LevelChunk chunk = new LevelChunk(owner.world, global, UpgradeData.EMPTY,
                        new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, sections, null, null);
                addChunkHolder(local, PlotChunkHolder.create(owner.world, global, getLightEngine(), chunk), true);
            }
            updateBoundingBox();
        }
    }

    private static final class TestHeatMapManager extends SubLevelHeatMapManager {
        int solidAdded;
        private TestHeatMapManager() { super(null); }
        @Override public void onSolidAdded(BlockPos pos) { solidAdded++; }
    }

    private static final class TestFloatingBlockController extends FloatingBlockController {
        int queued;
        private TestFloatingBlockController() { super(null); }
        @Override public void queueAddFloatingBlock(BlockState state, BlockPos pos) { queued++; }
    }

    private static final class TestMassTracker extends MassTracker {
        private final TestPlot plot;
        private final Vector3d com = new Vector3d();

        TestMassTracker(TestPlot plot) {
            super();
            this.plot = plot;
            recompute();
        }

        void recompute() {
            BoundingBox3ic b = plot.getBoundingBox();
            if (b != null) {
                com.set((b.minX() + (double) b.maxX() + 1.0) * 0.5,
                        (b.minY() + (double) b.maxY() + 1.0) * 0.5,
                        (b.minZ() + (double) b.maxZ() + 1.0) * 0.5);
            }
        }

        @Override public Vector3dc getCenterOfMass() { return com; }
    }
}

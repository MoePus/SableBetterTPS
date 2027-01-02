// Formal-Spec: formal/tla/CheckpointSave.tla sha256:8a9f26c88575b494a4f223b3c0eb840cfe791c9235a4598e6782ffa901fae41d
// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.MigrationResult;
import com.moepus.sablebettertps.api.migration.MigrationStatus;
import com.moepus.sablebettertps.api.migration.PackRequest;
import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.SableStructureTags;
import com.moepus.sablebettertps.api.migration.StructureVisitor;
import com.moepus.sablebettertps.api.migration.TeleportRequest;
import com.moepus.sablebettertps.api.migration.UnpackRequest;
import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.migration.math.PlotDeltaCalculator;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.Operation;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.WalRecord;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedSubLevel;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.StructureArchive;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData.DirectoryEntry;
import com.moepus.sablebettertps.migration.vault.StructureVaultStore;
import com.moepus.sablebettertps.storage.HoldingGroupAccess;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.SableConfig;
import dev.ryanhcode.sable.api.physics.PhysicsPipeline;
import dev.ryanhcode.sable.api.schematic.SubLevelSchematicSerializationContext;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelObserver;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelLoadingTicket;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.storage.SubLevelOccupancySavedData;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem;
import dev.ryanhcode.sable.util.SableNBTUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.slf4j.Logger;

/**
 * Core move-only structure migration, vault packing/unpacking, and lifecycle engine.
 *
 * <p>All mutating operations are enqueued with immediate in-flight mutual exclusion locks and
 * executed serially at {@code ServerTickEvent.Post} outside any physics step.
 */
public final class StructureMigrationEngine implements SableStructureApi {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int RECOVERY_RETRY_TICKS = 20;
    private static final int MAX_RECOVERY_RETRY_TICKS = 1200;
    private static final int MAX_HYDRATION_TICKS = 40;
    private static final int STABILIZATION_HOLD_TICKS = 3;
    private static final double MAX_HOLD_LINEAR_SPEED = 40.0;
    private static final int MIGRATION_TICKET_RADIUS = 3;
    private static final TicketType<ChunkPos> MIGRATION_TICKET =
            TicketType.create("sablebettertps_migration", Comparator.comparingLong(ChunkPos::toLong), 80);

    private static volatile StructureMigrationEngine activeEngine;

    private final MinecraftServer server;
    private final StructureVaultStore vaultStore;
    private final InFlightTransferWal wal;
    private final ConnectivityResolver connectivityResolver = new ConnectivityResolver();
    private final MigrationQueryImpl sharedQuery = new MigrationQueryImpl();

    private final Object lock = new Object();
    private final Set<UUID> inFlightSubLevels = new HashSet<>();
    private final Set<UUID> inFlightArchives = new HashSet<>();
    private final Queue<PendingTask> taskQueue = new ArrayDeque<>();
    private final List<StabilizationHold> stabilizationHolds = new ArrayList<>();
    private final Set<ServerLevel> observedLevels = Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private final Queue<PendingDirectoryRefresh> pendingDirectoryRefreshes = new ArrayDeque<>();

    private @Nullable PendingTask currentTask;
    private volatile boolean stopping;
    private int retryTicks;
    private int retryInterval = RECOVERY_RETRY_TICKS;
    private boolean recovering;
    private boolean ticking;

    private StructureMigrationEngine(MinecraftServer server, StructureVaultStore vaultStore, InFlightTransferWal wal) {
        this.server = server;
        this.vaultStore = vaultStore;
        this.wal = wal;
    }

    public static @Nullable StructureMigrationEngine getActive() {
        return activeEngine;
    }

    public static void onServerStarted(MinecraftServer server) {
        try {
            Path vaultDir = server.getWorldPath(LevelResource.ROOT).resolve("sable_vault");
            StructureVaultStore store = StructureVaultStore.open(vaultDir);
            InFlightTransferWal transferWal = InFlightTransferWal.openUnderVault(vaultDir);
            var engine = new StructureMigrationEngine(server, store, transferWal);
            engine.attachDirectoryObservers();
            MigrationRecoveryOps.runStartupRecovery(server, store, transferWal);
            activeEngine = engine;
            SableStructureApi.register(engine);
            LOGGER.info("Initialized StructureMigrationEngine with vault at {}", vaultDir);
        } catch (IOException ex) {
            LOGGER.error("Failed to initialize StructureMigrationEngine", ex);
        }
    }

    public static void onServerStopping(MinecraftServer server) {
        StructureMigrationEngine engine = activeEngine;
        if (engine != null && engine.server == server) {
            engine.stopping = true;
            engine.failAllPending("Server shutting down");
        }
    }

    public static void onServerStopped(MinecraftServer server) {
        StructureMigrationEngine engine = activeEngine;
        if (engine != null && engine.server == server) {
            engine.stopping = true;
            engine.failAllPending("Server stopped");
            engine.stabilizationHolds.clear();
            engine.observedLevels.clear();
            engine.pendingDirectoryRefreshes.clear();
            SableStructureApi.unregister(engine);
            RapierConstraintRegistry.clearAll();
            activeEngine = null;
        }
    }

    public static void onLevelLoad(ServerLevel level) {
        StructureMigrationEngine engine = activeEngine;
        if (engine != null && engine.server == level.getServer()) {
            engine.attachDirectoryObserver(level);
        }
    }

    public static void onLevelSave(ServerLevel level) {
        StructureMigrationEngine engine = activeEngine;
        if (engine != null && engine.server == level.getServer()) {
            engine.handleDimensionSaved(level);
        }
    }

    public static void onServerPostTick() {
        StructureMigrationEngine engine = activeEngine;
        if (engine != null) {
            engine.tickPost();
        }
    }

    // -------------------------------------------------------------------------
    // Public SableStructureApi implementation
    // -------------------------------------------------------------------------

    @Override
    public CompletableFuture<MigrationResult> teleport(TeleportRequest request) {
        Objects.requireNonNull(request, "request");
        return enqueueSubLevelTask(request.subLevelId(), future -> new TeleportTask(request, future));
    }

    @Override
    public CompletableFuture<MigrationResult> pack(PackRequest request,
            Function<List<ServerSubLevel>, CompoundTag> authorize) {
        Objects.requireNonNull(authorize, "authorize");
        Objects.requireNonNull(request, "request");
        return enqueueSubLevelTask(request.subLevelId(), future -> new PackTask(request, authorize, future));
    }

    @Override
    public boolean isMigrating(UUID id) {
        return currentTask != null && currentTask.lockedSubLevels.contains(id);
    }

    @Override
    public Set<UUID> archivedIds() {
        return vaultStore.listActiveArchives();
    }

    private static CompoundTag metadata(StructureArchive archive) {
        return archive.subLevels().getFirst().modData().getCompound(GroupStaging.METADATA).copy();
    }

    @Override
    public Optional<CompoundTag> archiveMetadata(UUID archiveId) throws IOException {
        return vaultStore.tryLoad(archiveId).map(StructureMigrationEngine::metadata);
    }

    @Override
    public CompletableFuture<MigrationResult> unpack(UUID archiveId, Function<CompoundTag, UnpackRequest> authorize) {
        Objects.requireNonNull(archiveId, "archiveId");
        Objects.requireNonNull(authorize, "authorize");
        var future = new CompletableFuture<MigrationResult>();
        if (stopping) {
            future.complete(MigrationResult.failure(
                    MigrationStatus.PREFLIGHT_FAILED, "Server is shutting down"));
            return future;
        }
        synchronized (lock) {
            if (stopping) {
                future.complete(MigrationResult.failure(
                        MigrationStatus.PREFLIGHT_FAILED, "Server is shutting down"));
                return future;
            }
            if (!inFlightArchives.add(archiveId)) {
                future.complete(MigrationResult.failure(
                        MigrationStatus.ALREADY_IN_FLIGHT,
                        "Archive is already being unpacked"));
                return future;
            }
            var task = new UnpackTask(archiveId, authorize, future);
            task.lockedArchives.add(archiveId);
            taskQueue.add(task);
        }
        return future;
    }

    @Override
    public CompletableFuture<MigrationResult> delete(ResourceKey<Level> dimension, UUID subLevelId) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(subLevelId, "subLevelId");
        return enqueueSubLevelTask(subLevelId, future -> new DeleteTask(dimension, subLevelId, future));
    }

    private CompletableFuture<MigrationResult> enqueueSubLevelTask(
            UUID subLevelId,
            java.util.function.Function<CompletableFuture<MigrationResult>, PendingTask> factory
    ) {
        var future = new CompletableFuture<MigrationResult>();
        if (stopping) {
            future.complete(MigrationResult.failure(
                    MigrationStatus.PREFLIGHT_FAILED, "Server is shutting down", subLevelId, null));
            return future;
        }
        synchronized (lock) {
            if (stopping) {
                future.complete(MigrationResult.failure(
                        MigrationStatus.PREFLIGHT_FAILED, "Server is shutting down", subLevelId, null));
                return future;
            }
            if (!inFlightSubLevels.add(subLevelId)) {
                future.complete(MigrationResult.failure(
                        MigrationStatus.ALREADY_IN_FLIGHT,
                        "Sub-level is already participating in an active migration",
                        subLevelId,
                        null));
                return future;
            }
            PendingTask task = factory.apply(future);
            task.lockedSubLevels.add(subLevelId);
            taskQueue.add(task);
        }
        return future;
    }

    @Override
    public boolean hasAnyStoredStructures(ResourceKey<Level> dimension) {
        Objects.requireNonNull(dimension, "dimension");
        return StructureDirectorySavedData.getOrCreate(server).hasAnyStoredStructures(dimension);
    }

    @Override
    public void forEachStructure(ResourceKey<Level> dimension, StructureVisitor visitor) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(visitor, "visitor");
        StructureDirectorySavedData.getOrCreate(server).forEachStructure(dimension, visitor);
    }

    // -------------------------------------------------------------------------
    // Frame-end serial commit barrier & stabilization holds
    // -------------------------------------------------------------------------

    private void tickPost() {
        if (stopping || ticking || recovering || SubLevelPhysicsSystem.IN_PHYSICS_STEP
                || SubLevelPhysicsSystem.currentlySteppingSystem != null) return;
        ticking = true;
        try {
            advanceMigrations();
        } finally {
            ticking = false;
        }
    }

    private void advanceMigrations() {
        if (wal.activeCount() == 0) {
            retryTicks = 0;
            retryInterval = RECOVERY_RETRY_TICKS;
        } else if (++retryTicks >= retryInterval) {
            retryTicks = 0;
            retryRecovery(null);
            retryInterval = Math.min(MAX_RECOVERY_RETRY_TICKS, retryInterval * 2);
        }
        drainPendingDirectoryRefreshes();
        tickStabilizationHolds();

        if (currentTask == null) {
            synchronized (lock) {
                currentTask = taskQueue.poll();
            }
        }
        if (currentTask == null) {
            return;
        }

        // Retry before looking up any live component: compensation can remove provisional instances.
        if (wal.intersects(currentTask.lockedSubLevels, currentTask.lockedArchives))
            retryRecovery(currentTask::conflicts);
        boolean done = false;
        try {
            done = currentTask.step(this);
        } catch (Throwable ex) {
            LOGGER.error("Unhandled exception in migration task", ex);
            currentTask.complete(MigrationResult.failure(MigrationStatus.INTERNAL_ERROR, ex.getMessage()));
            done = true;
        }
        if (done) {
            PendingTask finished = currentTask;
            currentTask = null;
            finished.releaseTickets();
            releaseLocks(finished);
        }
    }

    private void tickStabilizationHolds() {
        if (stabilizationHolds.isEmpty()) {
            return;
        }
        Iterator<StabilizationHold> it = stabilizationHolds.iterator();
        Vector3d lin = new Vector3d();
        Vector3d ang = new Vector3d();
        while (it.hasNext()) {
            StabilizationHold hold = it.next();
            hold.remainingTicks--;
            ServerSubLevelContainer container = SubLevelContainer.getContainer(hold.level);
            SubLevel raw = container != null ? container.getSubLevel(hold.subLevelId) : null;
            if (raw instanceof ServerSubLevel sub && !sub.isRemoved()) {
                PhysicsPipeline pipeline = container.physicsSystem().getPipeline();
                if (ChunkSectionMigrator.readMotion(sub, lin, ang)
                        && lin.lengthSquared() > MAX_HOLD_LINEAR_SPEED * MAX_HOLD_LINEAR_SPEED) {
                    lin.normalize(MAX_HOLD_LINEAR_SPEED);
                    pipeline.resetVelocity(sub);
                    pipeline.addLinearAndAngularVelocity(sub, lin, ang);
                }
            }
            if (hold.remainingTicks <= 0) {
                it.remove();
            }
        }
    }

    private void registerStabilizationHold(ServerLevel level, UUID subLevelId) {
        stabilizationHolds.add(new StabilizationHold(level, subLevelId, STABILIZATION_HOLD_TICKS));
    }

    private void releaseLocks(PendingTask task) {
        synchronized (lock) {
            inFlightSubLevels.removeAll(task.lockedSubLevels);
            inFlightArchives.removeAll(task.lockedArchives);
        }
    }

    private boolean tryLockAdditionalSubLevels(PendingTask task, Iterable<UUID> ids) {
        synchronized (lock) {
            for (UUID id : ids) {
                if (!task.lockedSubLevels.contains(id) && inFlightSubLevels.contains(id)) {
                    return false;
                }
            }
            for (UUID id : ids) {
                if (task.lockedSubLevels.add(id)) {
                    inFlightSubLevels.add(id);
                }
            }
            return true;
        }
    }

    private void failAllPending(String reason) {
        List<PendingTask> drained = new ArrayList<>();
        synchronized (lock) {
            if (currentTask != null) {
                drained.add(currentTask);
                currentTask = null;
            }
            drained.addAll(taskQueue);
            taskQueue.clear();
            inFlightSubLevels.clear();
            inFlightArchives.clear();
        }
        for (PendingTask task : drained) {
            task.releaseTickets();
            task.complete(MigrationResult.failure(MigrationStatus.INTERNAL_ERROR, reason));
        }
    }

    // -------------------------------------------------------------------------
    // Directory synchronization & checkpoint/startup WAL recovery
    // -------------------------------------------------------------------------

    private void attachDirectoryObservers() {
        for (ServerLevel level : server.getAllLevels()) {
            attachDirectoryObserver(level);
        }
    }

    private void attachDirectoryObserver(ServerLevel level) {
        if (!observedLevels.add(level)) {
            return;
        }
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) {
            return;
        }
        StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(server);
        for (ServerSubLevel existing : container.getAllSubLevels()) {
            if (!existing.isRemoved()) {
                upsertDirectoryEntry(dir, level, existing, null);
            }
        }
        container.addObserver(new SubLevelObserver() {
            @Override
            public void onSubLevelAdded(SubLevel subLevel) {
                if (subLevel instanceof ServerSubLevel serverSub) {
                    upsertDirectoryEntry(StructureDirectorySavedData.getOrCreate(server), level, serverSub, null);
                    pendingDirectoryRefreshes.add(new PendingDirectoryRefresh(level, serverSub.getUniqueId()));
                }
            }

            @Override
            public void onSubLevelRemoved(SubLevel subLevel, SubLevelRemovalReason reason) {
                StructureDirectorySavedData data = StructureDirectorySavedData.getOrCreate(server);
                if (reason == SubLevelRemovalReason.REMOVED) {
                    data.remove(subLevel.getUniqueId());
                } else {
                    if (subLevel instanceof ServerSubLevel serverSub) {
                        upsertDirectoryEntry(data, level, serverSub, null);
                    }
                    data.setLoaded(subLevel.getUniqueId(), false);
                }
            }
        });
    }

    private void drainPendingDirectoryRefreshes() {
        if (pendingDirectoryRefreshes.isEmpty()) {
            return;
        }
        StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(server);
        PendingDirectoryRefresh refresh;
        while ((refresh = pendingDirectoryRefreshes.poll()) != null) {
            ServerSubLevelContainer container = SubLevelContainer.getContainer(refresh.level());
            if (container == null) {
                continue;
            }
            SubLevel raw = container.getSubLevel(refresh.subLevelId());
            if (raw instanceof ServerSubLevel sub && !sub.isRemoved()) {
                upsertDirectoryEntry(dir, refresh.level(), sub, null);
            }
        }
    }

    static void upsertDirectoryEntry(
            StructureDirectorySavedData dir,
            ServerLevel level,
            ServerSubLevel sub,
            @Nullable List<UUID> connectedUuidsOverride
    ) {
        DirectoryEntry prev = dir.get(sub.getUniqueId());
        List<UUID> effectiveConnected = connectedUuidsOverride != null
                ? connectedUuidsOverride
                : (prev != null ? prev.explicitConnectedUuids() : List.of());

        Pose3d pose = sub.logicalPose();
        BoundingBox3dc b = sub.boundingBox();
        int blocks = ChunkSectionMigrator.measureOccupiedSections(sub).blockCount();
        boolean preservePrevMetadata = blocks == 0
                && prev != null
                && prev.dimension().equals(level.dimension())
                && prev.blockCount() > 0;

        double minX = preservePrevMetadata ? prev.minX() : (b != null ? b.minX() : pose.position().x());
        double minY = preservePrevMetadata ? prev.minY() : (b != null ? b.minY() : pose.position().y());
        double minZ = preservePrevMetadata ? prev.minZ() : (b != null ? b.minZ() : pose.position().z());
        double maxX = preservePrevMetadata ? prev.maxX() : (b != null ? b.maxX() : pose.position().x());
        double maxY = preservePrevMetadata ? prev.maxY() : (b != null ? b.maxY() : pose.position().y());
        double maxZ = preservePrevMetadata ? prev.maxZ() : (b != null ? b.maxZ() : pose.position().z());
        int effectiveBlocks = preservePrevMetadata ? prev.blockCount() : blocks;
        String effectiveName = sub.getName() != null
                ? sub.getName()
                : (preservePrevMetadata ? prev.displayName() : null);

        dir.upsert(new DirectoryEntry(
                sub.getUniqueId(),
                level.dimension(),
                pose.position().x(),
                pose.position().y(),
                pose.position().z(),
                minX, minY, minZ,
                maxX, maxY, maxZ,
                effectiveName,
                effectiveBlocks,
                true,
                effectiveConnected
        ));
    }

    private void handleDimensionSaved(ServerLevel level) {
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container != null) {
            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(server);
            for (ServerSubLevel live : container.getAllSubLevels()) {
                if (!live.isRemoved()) {
                    upsertDirectoryEntry(dir, level, live, null);
                }
            }
        }
        if (currentTask == null && wal.activeCount() != 0) retryRecovery(null);
    }

    private void retryRecovery(@Nullable Predicate<WalRecord> requested) {
        if (recovering) return;
        recovering = true;
        try {
            MigrationRecoveryOps.retryPending(server, vaultStore, wal, requested);
        } finally {
            recovering = false;
        }
    }

    /** Never let a ticket, entity or contributor callback skip the actual detach. */
    private static boolean detachSource(ServerSubLevelContainer container, ServerSubLevel source) {
        var id = source.getUniqueId();
        try {
            if (container.getSubLevel(id) == source) {
                container.removeSubLevel(source, SubLevelRemovalReason.REMOVED);
                if (container.getSubLevel(id) == null && container.getHoldingChunkMap().getHoldingSubLevel(id) == null)
                    return true;
            }
        } catch (RuntimeException ex) {
            LOGGER.warn("Retrying source retirement for {}", id, ex);
        }

        // Removal may have thrown after deregistration but before writing the deletion marker.
        // Retry storage compensation, not the external callbacks, and never detach a replacement.
        var remaining = container.getSubLevel(id);
        if (remaining != null && remaining != source) return false;
        try {
            var access = (HoldingGroupAccess) container.getHoldingChunkMap();
            access.sablebettertps$engine().purgeForRecovery(id);
            return true;
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Source {} still requires recovery", id, ex);
            return false;
        }
    }

    private MigrationResult finishMove(UUID txId, UUID root, @Nullable UUID archive, boolean removedAll,
                                       int affected, int movedEntities) {
        if (!removedAll) {
            // The durable target cannot be rolled back. Keep the WAL gate and provide the
            // archive ID for administrative recovery without reporting a successful transfer.
            LOGGER.error("Committed migration {} of {} requires source cleanup; archive={}", txId, root, archive);
            return new MigrationResult(MigrationStatus.INTERNAL_ERROR,
                    "Destination committed; source cleanup pending for transaction " + txId,
                    root, archive, 0, 0, null);
        }
        finishCommit(txId);
        return MigrationResult.success(root, archive, affected, movedEntities);
    }

    private void finishCommit(UUID txId) {
        try {
            wal.finishCommit(txId, vaultStore);
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Migration {} committed; retrying cleanup on the server tick", txId, ex);
        }
    }

    /** Roll back the resident entities and every target member before reactivating a backup.
     * If any detach fails, the STAGING decision must survive for a later compensation pass. */
    private void rollbackTarget(UUID txId, ServerSubLevelContainer dst, GroupStaging group,
                                List<Entity> residents, @Nullable UUID unlinkedArchive, Throwable failure) {
        LOGGER.error("Rolling back migration {}", txId, failure);
        group.rollback();
        for (var entity : residents) {
            if (!entity.isRemoved()) entity.discard();
        }
        boolean removedAll = true;
        for (var sub : group.staged().reversed()) {
            try {
                dst.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
                if (dst.getSubLevel(sub.getUniqueId()) != null) removedAll = false;
            } catch (Throwable ex) {
                removedAll = false;
                LOGGER.error("Cannot remove provisional member {}", sub.getUniqueId(), ex);
            }
        }
        if (!removedAll) return;
        try {
            if (unlinkedArchive != null && !vaultStore.rollbackUnlink(unlinkedArchive)) {
                throw new IOException("Missing backup " + unlinkedArchive);
            }
            wal.completeRecovery(txId);
        } catch (IOException ex) {
            LOGGER.error("Retaining incomplete rollback {}", txId, ex);
        }
    }

    private static boolean prepareRestore(ServerSubLevelContainer container, List<UUID> ids) {
        return container.getHoldingChunkMap() instanceof HoldingGroupAccess access
                && access.sablebettertps$engine().prepareRestore(Set.copyOf(ids));
    }

    private void sealTarget(UUID txId, ServerSubLevelContainer dst, List<ServerSubLevel> staged, List<UUID> expected)
            throws IOException {
        if (!staged.stream().map(SubLevel::getUniqueId).toList().equals(expected)) {
            throw new IOException("Incomplete staged group");
        }
        var access = (HoldingGroupAccess) dst.getHoldingChunkMap();
        access.sablebettertps$engine().checkpointRestored(staged);
        wal.markTargetDurable(txId);
    }

    // -------------------------------------------------------------------------
    // Shared validation, plot allocation & group lookup helpers
    // -------------------------------------------------------------------------

    private static @Nullable MigrationResult validateTargetPosition(
            ServerLevel dstLevel,
            Vector3dc targetPos,
            @Nullable UUID primaryId
    ) {
        if (!dstLevel.getWorldBorder().isWithinBounds(targetPos.x(), targetPos.z())) {
            return MigrationResult.failure(
                    MigrationStatus.OUT_OF_WORLD_BORDER,
                    "Target position is outside destination world border",
                    primaryId,
                    BlockPos.containing(targetPos.x(), targetPos.y(), targetPos.z()));
        }
        double removeMin = SableConfig.SUB_LEVEL_REMOVE_MIN.getAsDouble();
        double removeMax = SableConfig.SUB_LEVEL_REMOVE_MAX.getAsDouble();
        if (targetPos.y() <= removeMin || targetPos.y() >= removeMax) {
            return MigrationResult.failure(
                    MigrationStatus.OUT_OF_WORLD_BORDER,
                    "Target Y=" + targetPos.y() + " is outside valid vertical range (" + removeMin + ", " + removeMax + ")",
                    primaryId,
                    BlockPos.containing(targetPos.x(), targetPos.y(), targetPos.z()));
        }
        return null;
    }

    private static List<int[]> findFreePlots(ServerSubLevelContainer dstContainer, int required) {
        BitSet occupancy = dstContainer.getOccupancy();
        int side = 1 << dstContainer.getLogSideLength();
        int total = side * side;
        var result = new ArrayList<int[]>(required);
        int idx = occupancy.nextClearBit(0);
        while (idx >= 0 && idx < total && result.size() < required) {
            int plotX = idx % side;
            int plotZ = idx / side;
            if (dstContainer.getSubLevel(plotX, plotZ) == null) {
                result.add(new int[]{plotX, plotZ});
            }
            idx = occupancy.nextClearBit(idx + 1);
        }
        return result;
    }

    private static Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> buildGroupSchematicMappings(
            List<UUID> uuids,
            List<PlotDelta> deltas,
            List<Pose3dc> oldPoses,
            Pose3dc rootOldPose,
            Vector3dc rootTargetPos,
            Quaterniondc deltaRot
    ) {
        var mappings = new HashMap<UUID, SubLevelSchematicSerializationContext.SchematicMapping>(uuids.size());
        for (int i = 0; i < uuids.size(); i++) {
            UUID id = uuids.get(i);
            PlotDelta delta = deltas.get(i);
            Pose3dc oldPose = oldPoses.get(i);
            Vector3d targetPos = new Vector3d(oldPose.position()).sub(rootOldPose.position());
            deltaRot.transform(targetPos);
            targetPos.add(rootTargetPos);
            Quaterniond targetOri = new Quaterniond(deltaRot).mul(oldPose.orientation()).normalize();
            it.unimi.dsi.fastutil.Function<BlockPos, BlockPos> transform =
                    obj -> obj instanceof BlockPos pos ? delta.translate(pos) : null;
            mappings.put(id, new SubLevelSchematicSerializationContext.SchematicMapping(
                    targetPos, targetOri, id, transform));
        }
        return mappings;
    }

    private static boolean areAllPlotEntitiesLoaded(ServerLevel level, List<ServerSubLevel> component) {
        for (ServerSubLevel sub : component) {
            for (PlotChunkHolder holder : sub.getPlot().getLoadedChunks()) {
                var chunk = holder.getChunk();
                if (chunk != null && !level.areEntitiesLoaded(chunk.getPos().toLong())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean promoteUnloadedMembers(
            ServerLevel level,
            ServerSubLevelContainer container,
            List<UUID> unloadedIds
    ) {
        boolean promotedAny = false;
        for (UUID id : unloadedIds) {
            if (MigrationRecoveryOps.tryLoadUnloadedSubLevel(server, level, container, id)) {
                promotedAny = true;
            }
        }
        return promotedAny;
    }

    private static void computeRelativeTargetPose(
            Pose3dc rootOldPose,
            Pose3dc memberOldPose,
            Vector3dc rootTargetPos,
            Quaterniondc deltaRot,
            Vector3d outPos,
            Quaterniond outOri
    ) {
        outPos.set(memberOldPose.position()).sub(rootOldPose.position());
        deltaRot.transform(outPos);
        outPos.add(rootTargetPos);

        outOri.set(deltaRot).mul(memberOldPose.orientation()).normalize();
    }

    private record PendingDirectoryRefresh(ServerLevel level, UUID subLevelId) {}

    private static final class StabilizationHold {
        final ServerLevel level;
        final UUID subLevelId;
        int remainingTicks;

        StabilizationHold(ServerLevel level, UUID subLevelId, int remainingTicks) {
            this.level = level;
            this.subLevelId = subLevelId;
            this.remainingTicks = remainingTicks;
        }
    }

    private abstract static class PendingTask {
        final CompletableFuture<MigrationResult> future;
        final Set<UUID> lockedSubLevels = new HashSet<>();
        final Set<UUID> lockedArchives = new HashSet<>();
        final List<TicketHold> tickets = new ArrayList<>();
        int hydrationTicks;

        PendingTask(CompletableFuture<MigrationResult> future) {
            this.future = future;
        }

        abstract boolean step(StructureMigrationEngine engine);

        void complete(MigrationResult result) {
            future.complete(result);
        }

        boolean conflicts(WalRecord record) {
            return record.conflicts(lockedSubLevels, lockedArchives);
        }

        boolean blockedByRecovery(StructureMigrationEngine engine) {
            if (!engine.wal.intersects(lockedSubLevels, lockedArchives)) return false;
            complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED,
                    "Storage recovery is incomplete; retry after the disk error is resolved"));
            return true;
        }

        void addDestinationTicket(ServerLevel level, ChunkPos center) {
            for (TicketHold hold : tickets) {
                if (hold.level == level && hold.chunkPos.equals(center)) {
                    // Renew ticket periodically during multi-tick hydration
                    if (hydrationTicks > 0 && hydrationTicks % 20 == 0) {
                        level.getChunkSource().addRegionTicket(MIGRATION_TICKET, center, MIGRATION_TICKET_RADIUS, center);
                    }
                    return;
                }
            }
            level.getChunkSource().addRegionTicket(MIGRATION_TICKET, center, MIGRATION_TICKET_RADIUS, center);
            tickets.add(new TicketHold(level, center));
        }

        boolean isDestinationTicking(ServerLevel level, ChunkPos center) {
            return level.isPositionEntityTicking(center.getWorldPosition());
        }

        void releaseTickets() {
            for (TicketHold hold : tickets) {
                hold.level.getChunkSource().removeRegionTicket(MIGRATION_TICKET, hold.chunkPos, MIGRATION_TICKET_RADIUS, hold.chunkPos);
            }
            tickets.clear();
        }

        private record TicketHold(ServerLevel level, ChunkPos chunkPos) {}
    }

    // -------------------------------------------------------------------------
    // Teleport Task (same-dimension fast path & cross-dimension transaction)
    // -------------------------------------------------------------------------

    private static final class TeleportTask extends PendingTask {
        final TeleportRequest request;

        TeleportTask(TeleportRequest request, CompletableFuture<MigrationResult> future) {
            super(future);
            this.request = request;
        }

        @Override
        boolean step(StructureMigrationEngine engine) {
            ServerLevel srcLevel = engine.server.getLevel(request.sourceDimension());
            ServerLevel dstLevel = engine.server.getLevel(request.targetDimension());
            if (srcLevel == null || dstLevel == null) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Unknown source or target dimension",
                        request.subLevelId(), null));
                return true;
            }
            ServerSubLevelContainer srcContainer = SubLevelContainer.getContainer(srcLevel);
            ServerSubLevelContainer dstContainer = SubLevelContainer.getContainer(dstLevel);
            if (srcContainer == null || dstContainer == null) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "SubLevelContainer unavailable",
                        request.subLevelId(), null));
                return true;
            }

            // Preflight and hydration
            MigrationResult posErr = validateTargetPosition(dstLevel, request.targetPosition(), request.subLevelId());
            if (posErr != null) {
                complete(posErr);
                return true;
            }

            ChunkPos dstChunk = new ChunkPos(BlockPos.containing(
                    request.targetPosition().x(), request.targetPosition().y(), request.targetPosition().z()));
            addDestinationTicket(dstLevel, dstChunk);

            ConnectivityResolver.Resolution resolution = engine.connectivityResolver.resolve(
                    srcLevel, request.subLevelId(), request.includeConnected(), request.tetherPolicy(), engine.sharedQuery);

            if (!resolution.unloadedMemberIds().isEmpty()) {
                boolean promoted = engine.promoteUnloadedMembers(srcLevel, srcContainer, resolution.unloadedMemberIds());
                if (promoted && hydrationTicks++ < MAX_HYDRATION_TICKS) {
                    return false;
                }
                complete(MigrationResult.failure(MigrationStatus.NOT_FOUND,
                        "One or more sub-levels could not be loaded: " + resolution.unloadedMemberIds(),
                        request.subLevelId(), null));
                return true;
            }

            if (!engine.tryLockAdditionalSubLevels(this, resolution.componentIds())) {
                complete(MigrationResult.failure(MigrationStatus.ALREADY_IN_FLIGHT,
                        "Connected sub-level is already in flight", request.subLevelId(), null));
                return true;
            }

            if (resolution.hasRigidWorldAnchor()) {
                complete(MigrationResult.failure(MigrationStatus.RIGID_WORLD_ANCHOR,
                        "Structure is rigidly anchored to world terrain",
                        request.subLevelId(), resolution.rigidWorldAnchorPos()));
                return true;
            }
            if (resolution.hasBlockingTether()) {
                complete(MigrationResult.failure(MigrationStatus.EXTERNAL_TETHER_BLOCKED,
                        "Structure has an external detachable tether",
                        request.subLevelId(), resolution.blockingTetherPos()));
                return true;
            }

            var component = new ArrayList<ServerSubLevel>(resolution.componentIds().size());
            for (UUID id : resolution.componentIds()) {
                SubLevel raw = srcContainer.getSubLevel(id);
                if (!(raw instanceof ServerSubLevel sub) || sub.isRemoved()) {
                    complete(MigrationResult.failure(MigrationStatus.NOT_FOUND, "Sub-level disappeared during preflight: " + id,
                            request.subLevelId(), null));
                    return true;
                }
                component.add(sub);
            }

            ForbiddenBlockHit forbidden = findForbiddenBlock(component, SableStructureTags.CANNOT_TELEPORT);
            if (forbidden != null) {
                complete(MigrationResult.failure(
                        MigrationStatus.TELEPORT_FORBIDDEN_BLOCK,
                        "Structure contains a block forbidden from teleporting",
                        forbidden.subLevelId(),
                        forbidden.pos()));
                return true;
            }

            if (!areAllPlotEntitiesLoaded(srcLevel, component) || !isDestinationTicking(dstLevel, dstChunk)) {
                if (hydrationTicks++ < MAX_HYDRATION_TICKS) {
                    return false;
                }
                String reason = !areAllPlotEntitiesLoaded(srcLevel, component)
                        ? "Timed out waiting for plot chunk entities to load"
                        : "Timed out waiting for destination chunks to become ticking";
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, reason, request.subLevelId(), null));
                return true;
            }

            ServerSubLevel rootSub = component.get(0);
            Pose3d rootOldPose = new Pose3d(rootSub.logicalPose());
            Quaterniond rootTargetOri = request.targetOrientation() != null
                    ? new Quaterniond(request.targetOrientation()).normalize()
                    : new Quaterniond(rootOldPose.orientation()).normalize();
            Quaterniond deltaRot = new Quaterniond(rootTargetOri)
                    .mul(new Quaterniond(rootOldPose.orientation()).invert())
                    .normalize();

            if (blockedByRecovery(engine)) return true;
            if (srcLevel == dstLevel) {
                return executeSameDimensionFastPath(engine, srcLevel, srcContainer, component, resolution,
                        rootOldPose, deltaRot);
            }

            return executeCrossDimensionTeleport(engine, srcLevel, dstLevel, srcContainer, dstContainer,
                    component, resolution, rootOldPose, deltaRot);
        }

        private boolean executeSameDimensionFastPath(
                StructureMigrationEngine engine,
                ServerLevel level,
                ServerSubLevelContainer container,
                List<ServerSubLevel> component,
                ConnectivityResolver.Resolution resolution,
                Pose3d rootOldPose,
                Quaterniond deltaRot
        ) {
            EntityMigrationPipeline.WorldEntityPlan entityPlan = request.includeWorldEntities()
                    ? EntityMigrationPipeline.planWorldEntities(level, component)
                    : EntityMigrationPipeline.WorldEntityPlan.EMPTY;

            for (ConnectivityResolver.SeverableTether tether : resolution.tethersToSever()) {
                tether.sever(level);
            }

            var oldPosesById = new HashMap<UUID, Pose3d>(component.size());
            var newSubsById = new HashMap<UUID, ServerSubLevel>(component.size());
            PhysicsPipeline pipeline = container.physicsSystem().getPipeline();
            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(engine.server);
            List<UUID> connectedIds = new ArrayList<>(resolution.componentIds());

            Vector3d memberTargetPos = new Vector3d();
            Quaterniond memberTargetOri = new Quaterniond();
            Vector3d linVel = new Vector3d();
            Vector3d angVel = new Vector3d();

            for (ServerSubLevel sub : component) {
                Pose3d oldPose = new Pose3d(sub.logicalPose());
                oldPosesById.put(sub.getUniqueId(), oldPose);
                newSubsById.put(sub.getUniqueId(), sub);

                computeRelativeTargetPose(rootOldPose, oldPose, request.targetPosition(), deltaRot,
                        memberTargetPos, memberTargetOri);

                boolean hasMotion = ChunkSectionMigrator.readMotion(sub, linVel, angVel);
                if (hasMotion) {
                    deltaRot.transform(linVel);
                    deltaRot.transform(angVel);
                }

                sub.logicalPose().position().set(memberTargetPos);
                sub.logicalPose().orientation().set(memberTargetOri);
                pipeline.teleport(sub, memberTargetPos, memberTargetOri);
                sub.updateLastPose();
                if (hasMotion && linVel.isFinite() && angVel.isFinite()) {
                    pipeline.resetVelocity(sub);
                    pipeline.addLinearAndAngularVelocity(sub, linVel, angVel);
                }
                pipeline.wakeUp(sub);
                sub.updateBoundingBox();
                sub.forceUpdateGlobalBounds();
                engine.registerStabilizationHold(level, sub.getUniqueId());
                upsertDirectoryEntry(dir, level, sub, connectedIds);
            }

            int movedEntities = EntityMigrationPipeline.migrateWorldEntities(
                    level, level, entityPlan, oldPosesById, newSubsById, Map.of(), null, Map.of());
            complete(MigrationResult.success(request.subLevelId(), null, component.size(), movedEntities));
            return true;
        }

        private boolean executeCrossDimensionTeleport(
                StructureMigrationEngine engine,
                ServerLevel srcLevel,
                ServerLevel dstLevel,
                ServerSubLevelContainer srcContainer,
                ServerSubLevelContainer dstContainer,
                List<ServerSubLevel> component,
                ConnectivityResolver.Resolution resolution,
                Pose3d rootOldPose,
                Quaterniond deltaRot
        ) {
            List<int[]> freePlots = findFreePlots(dstContainer, component.size());
            if (freePlots.size() < component.size()) {
                complete(MigrationResult.failure(MigrationStatus.NO_FREE_PLOT,
                        "Destination dimension has insufficient free plot slots (needed " + component.size() + ")",
                        request.subLevelId(), null));
                return true;
            }

            int count = component.size();
            var deltas = new ArrayList<PlotDelta>(count);
            var deltasById = new HashMap<UUID, PlotDelta>(count);
            int[] srcRelXs = new int[count];
            int[] srcRelZs = new int[count];

            for (int i = 0; i < count; i++) {
                ServerSubLevel sub = component.get(i);
                int srcRelX = ChunkSectionMigrator.relativePlotX(srcContainer, sub.getPlot());
                int srcRelZ = ChunkSectionMigrator.relativePlotZ(srcContainer, sub.getPlot());
                srcRelXs[i] = srcRelX;
                srcRelZs[i] = srcRelZ;

                ChunkSectionMigrator.SectionRange range = ChunkSectionMigrator.measureOccupiedSections(sub);
                int minSec = range.isEmpty() ? srcLevel.getMinSection() : range.minSectionY();
                int maxSec = range.isEmpty() ? minSec : range.maxSectionY();
                int[] dstPlot = freePlots.get(i);
                PlotDeltaCalculator.Result calc = PlotDeltaCalculator.calculate(
                        srcRelX, srcRelZ, minSec, maxSec, dstPlot[0], dstPlot[1], dstLevel);
                if (calc instanceof PlotDeltaCalculator.Result.HeightExceeded exceeded) {
                    complete(MigrationResult.failure(MigrationStatus.HEIGHT_EXCEEDED,
                            "Structure requires " + exceeded.requiredSections() + " sections, destination allows " + exceeded.availableSections(),
                            sub.getUniqueId(), null));
                    return true;
                }
                PlotDelta delta = calc.deltaOrNull();
                deltas.add(delta);
                deltasById.put(sub.getUniqueId(), delta);
            }

            // Plan world accompanying entities BEFORE capturing snapshots (protecting against contraption save hooks)
            EntityMigrationPipeline.WorldEntityPlan entityPlan = request.includeWorldEntities()
                    ? EntityMigrationPipeline.planWorldEntities(srcLevel, component)
                    : EntityMigrationPipeline.WorldEntityPlan.EMPTY;

            // Capture source state
            List<UUID> componentIds = new ArrayList<>(resolution.componentIds());
            var snapshots = new ArrayList<ChunkSectionMigrator.LiveSubLevelSnapshot>(count);
            var oldPosesById = new HashMap<UUID, Pose3d>(count);
            var oldPoseList = new ArrayList<Pose3dc>(count);
            for (ServerSubLevel sub : component) {
                Pose3d oldPose = new Pose3d(sub.logicalPose());
                oldPosesById.put(sub.getUniqueId(), oldPose);
                oldPoseList.add(oldPose);
                snapshots.add(ChunkSectionMigrator.captureLiveSnapshot(
                        srcLevel, srcContainer, sub, componentIds, engine.sharedQuery));
            }

            CompoundTag rootData = snapshots.getFirst().modData();
            MigrationResult blocked = GroupStaging.capture(srcLevel, component, rootData, request.tetherPolicy(),
                    () -> snapshots.stream().flatMap(sub -> sub.chunks().stream()).flatMap(chunk -> chunk.blockEntities().stream()));
            if (blocked != null) {
                complete(blocked);
                return true;
            }
            if (!(srcContainer.getHoldingChunkMap() instanceof HoldingGroupAccess)
                    || !prepareRestore(dstContainer, componentIds)) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "Checked storage unavailable or target deletion still pending"));
                return true;
            }
            var groupLookup = new GroupStaging(dstLevel, false, componentIds, srcRelXs, srcRelZs, deltas,
                    new SimulatedRopes.Transform(rootOldPose.position(), request.targetPosition(), deltaRot));
            Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> groupMappings =
                    buildGroupSchematicMappings(componentIds, deltas, oldPoseList, rootOldPose, request.targetPosition(), deltaRot);

            UUID txId = UUID.randomUUID();
            try {
                engine.wal.beginStaging(
                        txId,
                        Operation.TELEPORT,
                        srcLevel.dimension().location().toString(),
                        dstLevel.dimension().location().toString(),
                        null,
                        componentIds
                );
            } catch (IOException ex) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "Failed writing WAL: " + ex.getMessage(),
                        request.subLevelId(), null));
                return true;
            }

            // Target staging
            var stagedSubs = groupLookup.staged();
            var spawnedResidents = new ArrayList<Entity>();
            var newSubsById = new HashMap<UUID, ServerSubLevel>(count);

            try {
                groupLookup.begin(rootData);
                for (int i = 0; i < snapshots.size(); i++) {
                    ChunkSectionMigrator.LiveSubLevelSnapshot snap = snapshots.get(i);
                    int[] dstPlot = freePlots.get(i);
                    PlotDelta delta = deltas.get(i);
                    ServerSubLevel staged = ChunkSectionMigrator.stageFromLiveSnapshot(
                            dstLevel, dstContainer, dstPlot[0], dstPlot[1], delta, groupLookup, groupMappings,
                            snap, rootOldPose, request.targetPosition(), deltaRot);
                    newSubsById.put(staged.getUniqueId(), staged);
                }

                // Materialize plot-resident entities only after all sub-levels are staged
                for (int i = 0; i < snapshots.size(); i++) {
                    spawnedResidents.addAll(EntityMigrationPipeline.spawnPlotResidents(
                            dstLevel, snapshots.get(i).plotResidents(), deltas.get(i), groupLookup));
                }
                groupLookup.finish();
                engine.sealTarget(txId, dstContainer, stagedSubs, componentIds);
            } catch (Throwable ex) {
                engine.rollbackTarget(txId, dstContainer, groupLookup, spawnedResidents, null, ex);
                // The destination observer used the same UUIDs while staging. Reinstate the
                // still-live source entries after removing all provisional destination plots.
                var directory = StructureDirectorySavedData.getOrCreate(engine.server);
                for (var source : component) upsertDirectoryEntry(directory, srcLevel, source, componentIds);
                complete(MigrationResult.failure(MigrationStatus.STAGE_FAILED, ex.getMessage(), request.subLevelId(), null));
                return true;
            }

            // Only a sealed target permits destructive source changes.
            for (ConnectivityResolver.SeverableTether tether : resolution.tethersToSever()) {
                try {
                    tether.sever(srcLevel);
                } catch (Throwable ex) {
                    LOGGER.warn("Failed severing external tether during commit", ex);
                }
            }

            boolean removedAll = true;
            for (int i = 0; i < count; i++) {
                ServerSubLevel srcSub = component.get(i);
                ServerSubLevel dstSub = stagedSubs.get(i);
                List<SubLevelLoadingTicket<?>> migratedTickets = List.of();
                try {
                    migratedTickets = SubLevelTicketOps.extractAndClearForceLoadTickets(srcLevel, srcContainer, srcSub);
                    EntityMigrationPipeline.purgeSourcePlotResidents(srcLevel, snapshots.get(i).plotResidents());
                    ChunkSectionMigrator.notifyContributorsBeforeSourceRemove(srcLevel, srcSub, engine.sharedQuery);
                } catch (Throwable ex) {
                    LOGGER.error("Source cleanup callback failed for {}", srcSub.getUniqueId(), ex);
                }
                removedAll &= detachSource(srcContainer, srcSub);
                try {
                    SubLevelTicketOps.applyForceLoadTickets(dstLevel, dstContainer, dstSub, migratedTickets);
                } catch (Throwable ex) {
                    LOGGER.error("Failed to transfer tickets to {}", dstSub.getUniqueId(), ex);
                }
            }

            var spawnedResidentsById = new HashMap<UUID, Entity>(spawnedResidents.size());
            for (Entity spawned : spawnedResidents) {
                spawnedResidentsById.put(spawned.getUUID(), spawned);
            }
            int movedEntities = EntityMigrationPipeline.migrateWorldEntities(
                    srcLevel, dstLevel, entityPlan, oldPosesById, newSubsById, deltasById, groupLookup, spawnedResidentsById);

            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(engine.server);
            for (ServerSubLevel staged : stagedSubs) {
                engine.registerStabilizationHold(dstLevel, staged.getUniqueId());
                upsertDirectoryEntry(dir, dstLevel, staged, componentIds);
            }

            groupLookup.committed();
            complete(engine.finishMove(txId, request.subLevelId(), null, removedAll, stagedSubs.size(), movedEntities));
            return true;
        }
    }

    // -------------------------------------------------------------------------
    // Pack Task (Live -> Vault Archive)
    // -------------------------------------------------------------------------

    private static final class PackTask extends PendingTask {
        final PackRequest request;

        final Function<List<ServerSubLevel>, CompoundTag> authorize;

        PackTask(PackRequest request, Function<List<ServerSubLevel>, CompoundTag> authorize,
                 CompletableFuture<MigrationResult> future) {
            super(future);
            this.request = request;
            this.authorize = authorize;
        }

        @Override
        boolean step(StructureMigrationEngine engine) {
            ServerLevel srcLevel = engine.server.getLevel(request.sourceDimension());
            if (srcLevel == null) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Unknown source dimension",
                        request.subLevelId(), null));
                return true;
            }
            ServerSubLevelContainer srcContainer = SubLevelContainer.getContainer(srcLevel);
            if (srcContainer == null) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "SubLevelContainer unavailable",
                        request.subLevelId(), null));
                return true;
            }

            // Preflight and hydration
            ConnectivityResolver.Resolution resolution = engine.connectivityResolver.resolve(
                    srcLevel, request.subLevelId(), request.includeConnected(), request.tetherPolicy(), engine.sharedQuery);

            if (!resolution.unloadedMemberIds().isEmpty()) {
                boolean promoted = engine.promoteUnloadedMembers(srcLevel, srcContainer, resolution.unloadedMemberIds());
                if (promoted && hydrationTicks++ < MAX_HYDRATION_TICKS) {
                    return false;
                }
                complete(MigrationResult.failure(MigrationStatus.NOT_FOUND,
                        "One or more sub-levels could not be loaded: " + resolution.unloadedMemberIds(),
                        request.subLevelId(), null));
                return true;
            }

            if (!engine.tryLockAdditionalSubLevels(this, resolution.componentIds())) {
                complete(MigrationResult.failure(MigrationStatus.ALREADY_IN_FLIGHT,
                        "Connected sub-level is already in flight", request.subLevelId(), null));
                return true;
            }

            if (resolution.hasRigidWorldAnchor()) {
                complete(MigrationResult.failure(MigrationStatus.RIGID_WORLD_ANCHOR,
                        "Structure is rigidly anchored to world terrain",
                        request.subLevelId(), resolution.rigidWorldAnchorPos()));
                return true;
            }
            if (resolution.hasBlockingTether()) {
                complete(MigrationResult.failure(MigrationStatus.EXTERNAL_TETHER_BLOCKED,
                        "Structure has an external detachable tether",
                        request.subLevelId(), resolution.blockingTetherPos()));
                return true;
            }

            var component = new ArrayList<ServerSubLevel>(resolution.componentIds().size());
            for (UUID id : resolution.componentIds()) {
                SubLevel raw = srcContainer.getSubLevel(id);
                if (!(raw instanceof ServerSubLevel sub) || sub.isRemoved()) {
                    complete(MigrationResult.failure(MigrationStatus.NOT_FOUND, "Sub-level not found: " + id,
                            request.subLevelId(), null));
                    return true;
                }
                component.add(sub);
            }

            ForbiddenBlockHit forbidden = findForbiddenBlock(component, SableStructureTags.CANNOT_PACK);
            if (forbidden != null) {
                complete(MigrationResult.failure(
                        MigrationStatus.PACK_FORBIDDEN_BLOCK,
                        "Structure contains a block forbidden from packing",
                        forbidden.subLevelId(),
                        forbidden.pos()));
                return true;
            }

            if (!areAllPlotEntitiesLoaded(srcLevel, component)) {
                if (hydrationTicks++ < MAX_HYDRATION_TICKS) {
                    return false;
                }
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED,
                        "Timed out waiting for plot chunk entities to load", request.subLevelId(), null));
                return true;
            }

            if (blockedByRecovery(engine)) return true;
            if (!(srcContainer.getHoldingChunkMap() instanceof HoldingGroupAccess)) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "Packing requires checked storage"));
                return true;
            }
            CompoundTag metadata = authorize.apply(List.copyOf(component));
            if (metadata == null) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Pack authorization expired"));
                return true;
            }

            // Side-effect-free capture & durable atomic vault persistence
            List<UUID> componentIds = new ArrayList<>(resolution.componentIds());
            var capturedEntries = new ArrayList<ChunkSectionMigrator.CapturedArchiveEntry>(component.size());
            var archivedSubs = new ArrayList<ArchivedSubLevel>(component.size());
            int totalBlocks = 0;
            for (ServerSubLevel sub : component) {
                ChunkSectionMigrator.CapturedArchiveEntry entry = ChunkSectionMigrator.captureToArchive(
                        srcLevel, srcContainer, sub, componentIds, engine.sharedQuery);
                capturedEntries.add(entry);
                archivedSubs.add(entry.archivedSubLevel());
                totalBlocks += entry.archivedSubLevel().blockCount();
            }

            CompoundTag rootData = archivedSubs.getFirst().modData();
            MigrationResult blocked = GroupStaging.capture(srcLevel, component, rootData, request.tetherPolicy(),
                    () -> archivedSubs.stream().flatMap(sub -> sub.chunks().stream()).flatMap(chunk -> chunk.blockEntities().stream()));
            if (blocked != null) {
                complete(blocked);
                return true;
            }
            if (!metadata.isEmpty()) rootData.put(GroupStaging.METADATA, metadata.copy());

            UUID archiveId = UUID.randomUUID();
            UUID txId = UUID.randomUUID();
            String displayName = request.displayNameOverride() != null
                    ? request.displayNameOverride()
                    : component.get(0).getName();
            var archive = new StructureArchive(
                    archiveId,
                    request.subLevelId(),
                    System.currentTimeMillis(),
                    displayName,
                    totalBlocks,
                    srcLevel.dimension().location().toString(),
                    archivedSubs
            );

            try {
                engine.wal.beginStaging(
                        txId,
                        Operation.PACK,
                        srcLevel.dimension().location().toString(),
                        null,
                        archiveId,
                        componentIds
                );
                engine.vaultStore.store(archive);
                engine.wal.markCommittedPendingFlush(txId);
            } catch (IOException ex) {
                try {
                    engine.vaultStore.deleteActive(archiveId);
                    engine.wal.completeRecovery(txId);
                } catch (IOException cleanupEx) {
                    LOGGER.error("Failed rolling back pack archive {}", archiveId, cleanupEx);
                }
                complete(MigrationResult.failure(MigrationStatus.STAGE_FAILED,
                        "Failed writing vault archive: " + ex.getMessage(), request.subLevelId(), null));
                return true;
            }

            // Commit boundary (non-rollback): eject passengers, kick living entities, purge archived residents, remove sub-levels
            for (ConnectivityResolver.SeverableTether tether : resolution.tethersToSever()) {
                try {
                    tether.sever(srcLevel);
                } catch (Throwable ex) {
                    LOGGER.warn("Failed severing external tether during pack commit", ex);
                }
            }

            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(engine.server);
            boolean removedAll = true;
            for (int i = 0; i < component.size(); i++) {
                ServerSubLevel sub = component.get(i);
                try {
                    SubLevelTicketOps.extractAndClearForceLoadTickets(srcLevel, srcContainer, sub);
                    EntityMigrationPipeline.finalizeSourcePackEntities(
                            srcLevel, sub, capturedEntries.get(i).plotResidents());
                    ChunkSectionMigrator.notifyContributorsBeforeSourceRemove(srcLevel, sub, engine.sharedQuery);
                } catch (Throwable ex) {
                    LOGGER.error("Pack cleanup callback failed for {}", sub.getUniqueId(), ex);
                }
                if (detachSource(srcContainer, sub)) dir.remove(sub.getUniqueId());
                else removedAll = false;
            }

            complete(engine.finishMove(txId, request.subLevelId(), archiveId, removedAll, component.size(), 0));
            return true;
        }
    }

    // -------------------------------------------------------------------------
    // Unpack Task (Vault Archive -> Live)
    // -------------------------------------------------------------------------

    private static final class UnpackTask extends PendingTask {
        final UUID archiveId;
        final Function<CompoundTag, UnpackRequest> authorize;
        @Nullable StructureArchive loadedArchive;

        UnpackTask(UUID archiveId, Function<CompoundTag, UnpackRequest> authorize, CompletableFuture<MigrationResult> future) {
            super(future);
            this.archiveId = archiveId;
            this.authorize = authorize;
        }

        @Override
        boolean step(StructureMigrationEngine engine) {
            // Before opening the file we know only the archive ID, not the member IDs.
            // ARCHIVE_NOT_FOUND authorizes callers to permanently clear the player's claim.
            if (blockedByRecovery(engine)) return true;
            if (engine.vaultStore.unlinkPending(archiveId)) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED,
                        "Archive recovery pending: " + archiveId));
                return true;
            }
            if (loadedArchive == null) {
                try {
                    Optional<StructureArchive> opt = engine.vaultStore.tryLoad(archiveId);
                    if (opt.isEmpty()) {
                        complete(MigrationResult.failure(MigrationStatus.ARCHIVE_NOT_FOUND,
                                "Archive not found or already consumed: " + archiveId));
                        return true;
                    }
                    loadedArchive = opt.get();
                } catch (StructureArchiveCodec.ArchiveCorruptedException ex) {
                    complete(MigrationResult.failure(MigrationStatus.ARCHIVE_CORRUPTED, ex.getMessage()));
                    return true;
                } catch (IOException ex) {
                    complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, ex.getMessage()));
                    return true;
                }
            }

            StructureArchive archive = loadedArchive;
            UnpackRequest request = authorize.apply(metadata(archive));
            if (request == null || !archiveId.equals(request.archiveId()) || !archiveId.equals(archive.archiveId())) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Unpack authorization expired"));
                return true;
            }
            ServerLevel dstLevel = engine.server.getLevel(request.targetDimension());
            if (dstLevel == null) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Unknown target dimension"));
                return true;
            }
            ServerSubLevelContainer dstContainer = SubLevelContainer.getContainer(dstLevel);
            if (dstContainer == null) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "SubLevelContainer unavailable"));
                return true;
            }

            if (!engine.tryLockAdditionalSubLevels(this, archive.subLevelUuids())) {
                complete(MigrationResult.failure(MigrationStatus.ALREADY_IN_FLIGHT,
                        "One or more archived sub-level UUIDs are already in flight",
                        archive.rootSubLevelUuid(), null));
                return true;
            }

            if (blockedByRecovery(engine)) return true;
            if (!engine.vaultStore.contains(archiveId)) {
                complete(MigrationResult.failure(MigrationStatus.ARCHIVE_NOT_FOUND, "Archive is no longer active"));
                return true;
            }
            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(engine.server);
            for (UUID id : archive.subLevelUuids()) {
                if (dir.isLive(id) || dstContainer.getSubLevel(id) != null) {
                    complete(MigrationResult.failure(MigrationStatus.DUPLICATE_LIVE_UUID,
                            "Sub-level UUID already exists live in world: " + id, id, null));
                    return true;
                }
            }

            MigrationResult posErr = validateTargetPosition(dstLevel, request.targetPosition(), archive.rootSubLevelUuid());
            if (posErr != null) {
                complete(posErr);
                return true;
            }

            ChunkPos dstChunk = new ChunkPos(BlockPos.containing(
                    request.targetPosition().x(), request.targetPosition().y(), request.targetPosition().z()));
            addDestinationTicket(dstLevel, dstChunk);
            if (!isDestinationTicking(dstLevel, dstChunk)) {
                if (hydrationTicks++ < MAX_HYDRATION_TICKS) {
                    return false;
                }
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED,
                        "Timed out waiting for destination chunks to become ticking", archive.rootSubLevelUuid(), null));
                return true;
            }

            List<ArchivedSubLevel> archivedSubs = archive.subLevels();
            int count = archivedSubs.size();
            List<int[]> freePlots = findFreePlots(dstContainer, count);
            if (freePlots.size() < count) {
                complete(MigrationResult.failure(MigrationStatus.NO_FREE_PLOT,
                        "Destination dimension has insufficient free plot slots", archive.rootSubLevelUuid(), null));
                return true;
            }

            var deltas = new ArrayList<PlotDelta>(count);
            int[] srcRelXs = new int[count];
            int[] srcRelZs = new int[count];
            var oldPoseList = new ArrayList<Pose3dc>(count);

            for (int i = 0; i < count; i++) {
                ArchivedSubLevel archived = archivedSubs.get(i);
                int srcRelX = archived.archivedPlotOrigin().plotX();
                int srcRelZ = archived.archivedPlotOrigin().plotZ();
                srcRelXs[i] = srcRelX;
                srcRelZs[i] = srcRelZ;
                oldPoseList.add(SableNBTUtils.readPose3d(archived.poseTag()));

                int[] dstPlot = freePlots.get(i);
                PlotDeltaCalculator.Result calc = PlotDeltaCalculator.calculate(
                        srcRelX, srcRelZ,
                        archived.archivedPlotOrigin().minSectionY(),
                        archived.maxSectionY(),
                        dstPlot[0], dstPlot[1], dstLevel);
                if (calc instanceof PlotDeltaCalculator.Result.HeightExceeded exceeded) {
                    complete(MigrationResult.failure(MigrationStatus.HEIGHT_EXCEEDED,
                            "Archived structure requires " + exceeded.requiredSections() + " sections, destination allows " + exceeded.availableSections(),
                            archived.subLevelUuid(), null));
                    return true;
                }
                deltas.add(calc.deltaOrNull());
            }

            if (!prepareRestore(dstContainer, archive.subLevelUuids())) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "Checked storage unavailable or target deletion still pending"));
                return true;
            }
            // WAL staging
            UUID txId = UUID.randomUUID();
            try {
                engine.wal.beginStaging(
                        txId,
                        Operation.UNPACK,
                        null,
                        dstLevel.dimension().location().toString(),
                        archive.archiveId(),
                        archive.subLevelUuids()
                );
            } catch (IOException ex) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "Failed writing WAL: " + ex.getMessage(),
                        archive.rootSubLevelUuid(), null));
                return true;
            }

            // Target staging
            Pose3dc rootOldPose = oldPoseList.get(0);
            Quaterniond rootTargetOri = request.targetOrientation() != null
                    ? new Quaterniond(request.targetOrientation()).normalize()
                    : new Quaterniond(rootOldPose.orientation()).normalize();
            Quaterniond deltaRot = new Quaterniond(rootTargetOri)
                    .mul(new Quaterniond(rootOldPose.orientation()).invert())
                    .normalize();

            var groupLookup = new GroupStaging(dstLevel, true, archive.subLevelUuids(), srcRelXs, srcRelZs, deltas,
                    new SimulatedRopes.Transform(rootOldPose.position(), request.targetPosition(), deltaRot));
            Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> groupMappings =
                    buildGroupSchematicMappings(archive.subLevelUuids(), deltas, oldPoseList,
                            rootOldPose, request.targetPosition(), deltaRot);

            var stagedSubs = groupLookup.staged();
            var spawnedResidents = new ArrayList<Entity>();

            boolean unlinked = false;
            try {
                groupLookup.begin(archivedSubs.getFirst().modData());
                for (int i = 0; i < count; i++) {
                    ArchivedSubLevel archived = archivedSubs.get(i);
                    int[] dstPlot = freePlots.get(i);
                    ChunkSectionMigrator.stageFromArchive(
                            dstLevel, dstContainer, dstPlot[0], dstPlot[1], deltas.get(i), groupLookup, groupMappings,
                            archived, rootOldPose, oldPoseList.get(i), request.targetPosition(), deltaRot);
                }

                // Materialize archived plot-resident entities only after all sub-levels are staged
                for (int i = 0; i < count; i++) {
                    ArchivedSubLevel archived = archivedSubs.get(i);
                    var residents = new ArrayList<EntityMigrationPipeline.CapturedResidentEntity>(archived.plotEntities().size());
                    for (CompoundTag entityTag : archived.plotEntities()) {
                        UUID eid = entityTag.hasUUID("UUID") ? entityTag.getUUID("UUID") : UUID.randomUUID();
                        var posList = entityTag.getList("Pos", net.minecraft.nbt.Tag.TAG_DOUBLE);
                        double ex = posList.size() == 3 ? posList.getDouble(0) : 0.0;
                        double ey = posList.size() == 3 ? posList.getDouble(1) : 0.0;
                        double ez = posList.size() == 3 ? posList.getDouble(2) : 0.0;
                        residents.add(new EntityMigrationPipeline.CapturedResidentEntity(eid, entityTag, ex, ey, ez));
                    }
                    spawnedResidents.addAll(EntityMigrationPipeline.spawnPlotResidents(
                            dstLevel, residents, deltas.get(i), groupLookup));
                }
                groupLookup.finish();
                unlinked = engine.vaultStore.stageUnlink(archiveId);
                if (!unlinked) {
                    throw new IOException("Archive was already consumed: " + archiveId);
                }
                engine.sealTarget(txId, dstContainer, stagedSubs, archive.subLevelUuids());
            } catch (Throwable ex) {
                engine.rollbackTarget(txId, dstContainer, groupLookup, spawnedResidents, unlinked ? archiveId : null, ex);
                complete(MigrationResult.failure(MigrationStatus.STAGE_FAILED, ex.getMessage(),
                        archive.rootSubLevelUuid(), null));
                return true;
            }

            List<UUID> allIds = archive.subLevelUuids();
            for (ServerSubLevel staged : stagedSubs) {
                engine.registerStabilizationHold(dstLevel, staged.getUniqueId());
                upsertDirectoryEntry(dir, dstLevel, staged, allIds);
            }

            groupLookup.committed();
            engine.finishCommit(txId);
            complete(MigrationResult.success(archive.rootSubLevelUuid(), archive.archiveId(), stagedSubs.size(), 0));
            return true;
        }
    }

    // -------------------------------------------------------------------------
    // Delete Task (live or unloaded full-chain cleanup)
    // -------------------------------------------------------------------------

    private static final class DeleteTask extends PendingTask {
        final ResourceKey<Level> dimension;
        final UUID subLevelId;

        DeleteTask(ResourceKey<Level> dimension, UUID subLevelId, CompletableFuture<MigrationResult> future) {
            super(future);
            this.dimension = dimension;
            this.subLevelId = subLevelId;
        }

        @Override
        boolean step(StructureMigrationEngine engine) {
            ServerLevel level = engine.server.getLevel(dimension);
            if (level == null) {
                complete(MigrationResult.failure(MigrationStatus.INVALID_REQUEST, "Unknown dimension", subLevelId, null));
                return true;
            }
            ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
            if (container == null) {
                complete(MigrationResult.failure(MigrationStatus.PREFLIGHT_FAILED, "SubLevelContainer unavailable", subLevelId, null));
                return true;
            }

            if (blockedByRecovery(engine)) return true;
            SubLevel raw = container.getSubLevel(subLevelId);
            if (raw == null) {
                MigrationRecoveryOps.tryLoadUnloadedSubLevel(engine.server, level, container, subLevelId);
                raw = container.getSubLevel(subLevelId);
            }

            StructureDirectorySavedData dir = StructureDirectorySavedData.getOrCreate(engine.server);
            if (raw instanceof ServerSubLevel sub && !sub.isRemoved()) {
                SubLevelTicketOps.extractAndClearForceLoadTickets(level, container, sub);
                ChunkSectionMigrator.notifyContributorsBeforeSourceRemove(level, sub, engine.sharedQuery);
                container.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
                dir.remove(subLevelId);
                SubLevelOccupancySavedData.getOrLoad(level).setDirty();
                complete(MigrationResult.success(subLevelId, null, 1, 0));
                return true;
            }

            SubLevelTicketOps.clearResidualTicketMaps(level, container, null, subLevelId);
            if (dir.remove(subLevelId)) {
                SubLevelOccupancySavedData.getOrLoad(level).setDirty();
                complete(MigrationResult.success(subLevelId, null, 1, 0));
            } else {
                complete(MigrationResult.failure(MigrationStatus.NOT_FOUND, "Sub-level not found: " + subLevelId, subLevelId, null));
            }
            return true;
        }
    }

    record ForbiddenBlockHit(UUID subLevelId, BlockPos pos) {}

    /**
     * Two-phase tag check across every sub-level in {@code component}:
     * first skips sections whose palette cannot contain {@code tag}, then scans matching sections
     * voxel-by-voxel so stale palette entries or global palettes never cause false positives.
     */
    static @Nullable ForbiddenBlockHit findForbiddenBlock(List<ServerSubLevel> component, TagKey<Block> tag) {
        Predicate<BlockState> predicate = state -> state.is(tag);
        for (int c = 0, cn = component.size(); c < cn; c++) {
            ServerSubLevel sub = component.get(c);
            for (PlotChunkHolder holder : sub.getPlot().getLoadedChunks()) {
                LevelChunk chunk = holder.getChunk();
                if (chunk == null) {
                    continue;
                }
                int minSection = chunk.getMinSection();
                int chunkMinX = chunk.getPos().getMinBlockX();
                int chunkMinZ = chunk.getPos().getMinBlockZ();
                LevelChunkSection[] sections = chunk.getSections();
                for (int i = 0; i < sections.length; i++) {
                    LevelChunkSection section = sections[i];
                    if (section == null || section.hasOnlyAir() || !section.maybeHas(predicate)) {
                        continue;
                    }
                    int sectionBaseY = (minSection + i) << 4;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                if (section.getBlockState(x, y, z).is(tag)) {
                                    return new ForbiddenBlockHit(
                                            sub.getUniqueId(),
                                            new BlockPos(chunkMinX + x, sectionBaseY + y, chunkMinZ + z)
                                    );
                                }
                            }
                        }
                    }
                }
            }
        }
        return null;
    }
}

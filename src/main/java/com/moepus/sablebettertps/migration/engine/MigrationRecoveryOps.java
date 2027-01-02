// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.migration.vault.InFlightTransferWal;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.Operation;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.State;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.WalRecord;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData.DirectoryEntry;
import com.moepus.sablebettertps.migration.vault.StructureVaultStore;
import com.moepus.sablebettertps.storage.CheckedSubLevelStorage;
import com.moepus.sablebettertps.storage.HoldingGroupAccess;
import com.moepus.sablebettertps.storage.StorageReadStatus;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelTicketInfo;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.storage.HoldingSubLevel;
import dev.ryanhcode.sable.sublevel.storage.holding.GlobalSavedSubLevelPointer;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Startup WAL crash recovery, persistence verification, and unloaded sub-level loading helpers.
 */
final class MigrationRecoveryOps {
    private static final Logger LOGGER = LogUtils.getLogger();

    private MigrationRecoveryOps() {
    }

    static void runStartupRecovery(MinecraftServer server, StructureVaultStore store, InFlightTransferWal wal)
            throws IOException {
        var plan = wal.scanForRecovery();
        if (!plan.corruptedFiles().isEmpty()) {
            LOGGER.error("Quarantined corrupted migration WAL files: {}", plan.corruptedFiles());
        }
        var orphans = new HashSet<>(store.listUnlinkingArchives());
        for (var rec : wal.pending()) orphans.remove(rec.archiveId());
        // No decision record: absence could also mean a later dismantle or re-pack.
        // Never mint an active archive from ambiguous evidence.
        if (!orphans.isEmpty()) LOGGER.error("Unlinked archives without a WAL require manual recovery: {}", orphans);
        for (var rec : plan.toRollback()) reconcile(server, store, wal, rec);
        for (var rec : plan.toRollForward()) reconcile(server, store, wal, rec);
    }

    static void retryPending(MinecraftServer server, StructureVaultStore store, InFlightTransferWal wal,
                             @Nullable Predicate<WalRecord> requested) {
        for (var rec : wal.pending()) {
            if (requested != null && !requested.test(rec)) continue;
            reconcile(server, store, wal, rec);
        }
    }

    private static void reconcile(MinecraftServer server, StructureVaultStore store, InFlightTransferWal wal,
                                  WalRecord rec) {
        try {
            var directory = StructureDirectorySavedData.getOrCreate(server);
            var source = resolveLevel(server, rec.sourceDimension());
            var target = resolveLevel(server, rec.targetDimension());
            if (rec.state() == State.STAGING) {
                rollback(store, rec, source, target, directory);
                wal.completeRecovery(rec.txId());
                return;
            }
            if (rec.operation() == Operation.PACK) {
                if (!store.contains(rec.archiveId())) throw new IOException("Missing committed archive " + rec.archiveId());
                purgeResidualSubLevels(source, rec.subLevelUuids(), directory);
            } else {
                if (rec.state() != State.TARGET_DURABLE && !resolveLegacy(store, wal, rec, source, target, directory))
                    return;
                if (rec.operation() == Operation.TELEPORT) purgeResidualSubLevels(source, rec.subLevelUuids(), directory);
                syncDirectoryForPersistedLevel(target, rec.subLevelUuids(), directory);
            }
            wal.finishCommit(rec.txId(), store);
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Retaining migration WAL {} for retry", rec.txId(), ex);
        }
    }

    private static void rollback(StructureVaultStore store, WalRecord rec,
                                 ServerLevel source, ServerLevel target, StructureDirectorySavedData directory)
            throws IOException {
        if (rec.operation() == Operation.PACK) {
            store.deleteActive(rec.archiveId());
            return;
        }
        purgeResidualSubLevels(target, rec.subLevelUuids(), directory);
        if (rec.operation() == Operation.UNPACK) {
            if (!store.rollbackUnlink(rec.archiveId()) && !store.contains(rec.archiveId()))
                throw new IOException("Missing rollback archive " + rec.archiveId());
        } else {
            syncDirectoryForPersistedLevel(source, rec.subLevelUuids(), directory);
        }
    }

    /** Old WALs were committed before the first save. Only these require disk inference. */
    private static boolean resolveLegacy(StructureVaultStore store, InFlightTransferWal wal, WalRecord rec,
                                         ServerLevel source, ServerLevel target, StructureDirectorySavedData directory)
            throws IOException {
        if (isPersistedInLevel(target, rec.subLevelUuids())) {
            wal.markTargetDurable(rec.txId());
            return true;
        }
        if (rec.operation() == Operation.UNPACK) {
            if (!store.rollbackUnlink(rec.archiveId()) && !store.contains(rec.archiveId()))
                throw new IOException("Missing legacy backup " + rec.archiveId());
            for (UUID id : rec.subLevelUuids()) directory.remove(id);
        } else {
            if (!isPersistedInLevel(source, rec.subLevelUuids())) throw new IOException("No confirmed teleport source");
            syncDirectoryForPersistedLevel(source, rec.subLevelUuids(), directory);
        }
        wal.completeRecovery(rec.txId());
        return false;
    }

    static @Nullable ServerLevel resolveLevel(MinecraftServer server, @Nullable String dimId) {
        if (dimId == null) {
            return null;
        }
        ResourceLocation loc = ResourceLocation.tryParse(dimId);
        if (loc == null) {
            return null;
        }
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, loc));
    }

    /** Recovery must distinguish proven absence from partial groups and unreadable storage. */
    static boolean isPersistedInLevel(@Nullable ServerLevel level, List<UUID> ids) throws IOException {
        var container = level == null ? null : SubLevelContainer.getContainer(level);
        if (container == null || ids.isEmpty()) throw new IOException("Missing recovery target: " + level);
        var storage = container.getHoldingChunkMap().getStorage();
        if (!(storage instanceof CheckedSubLevelStorage checked)) throw new IOException("Unchecked storage: " + level);
        int persisted = 0;
        for (UUID id : ids) {
            var state = checked.sablebettertps$coordinator().persisted(id);
            if (state == StorageReadStatus.ABSENT && (container.getSubLevel(id) != null
                    || container.getHoldingChunkMap().getHoldingSubLevel(id) != null))
                throw new IOException("Unsaved member " + id);
            if (state == StorageReadStatus.IO_ERROR) throw new IOException("Uncertain persistence for " + id);
            if (state == StorageReadStatus.PRESENT) persisted++;
        }
        if (persisted != 0 && persisted != ids.size()) throw new IOException("Partially saved structure " + ids);
        return persisted == ids.size();
    }

    static boolean tryLoadUnloadedSubLevel(
            MinecraftServer server,
            ServerLevel level,
            ServerSubLevelContainer container,
            UUID id
    ) {
        if (container.getSubLevel(id) != null) {
            return true;
        }
        var holdingMap = container.getHoldingChunkMap();
        HoldingSubLevel holding = holdingMap.getHoldingSubLevel(id);
        if (holding != null) {
            holdingMap.loadHoldingSubLevel(holding);
            return true;
        }
        SubLevelTicketInfo ticketInfo = container.getAllTickets().get(id);
        if (ticketInfo != null && ticketInfo.getPointer() != null) {
            holdingMap.snatchAndLoad(ticketInfo.getPointer(), id);
            return true;
        }
        if (holdingMap instanceof HoldingGroupAccess access) {
            if (holdingMap.getStorage() instanceof CheckedSubLevelStorage checked
                    && checked.sablebettertps$coordinator().isKnownAbsent(id)) {
                return false;
            }
            DirectoryEntry prev = StructureDirectorySavedData.getOrCreate(server).get(id);
            ChunkPos hintChunk = (prev != null && prev.dimension().equals(level.dimension()))
                    ? new ChunkPos(BlockPos.containing(prev.posX(), prev.posY(), prev.posZ()))
                    : ChunkPos.ZERO;
            access.sablebettertps$engine().snatchAndLoad(
                    new GlobalSavedSubLevelPointer(hintChunk, (short) 0, (short) 0), id);
            return container.getSubLevel(id) != null;
        }
        return false;
    }

    private static void syncDirectoryForPersistedLevel(
            @Nullable ServerLevel level,
            List<UUID> uuids,
            StructureDirectorySavedData directory
    ) {
        if (level == null) {
            return;
        }
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) {
            return;
        }
        for (UUID id : uuids) {
            SubLevel live = container.getSubLevel(id);
            if (live instanceof ServerSubLevel sub && !sub.isRemoved()) {
                StructureMigrationEngine.upsertDirectoryEntry(directory, level, sub, uuids);
            }
        }
    }

    private static void purgeResidualSubLevels(@Nullable ServerLevel level, List<UUID> ids,
                                               StructureDirectorySavedData directory) throws IOException {
        var container = level == null ? null : SubLevelContainer.getContainer(level);
        if (container == null || !(container.getHoldingChunkMap() instanceof HoldingGroupAccess access))
            throw new IOException("Cannot retire migration residue in " + level);
        for (UUID id : ids) {
            access.sablebettertps$engine().purgeForRecovery(id);
            var entry = directory.get(id);
            if (entry != null && entry.dimension().equals(level.dimension())) directory.remove(id);
        }
    }
}

package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.migration.vault.InFlightTransferWal;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.Operation;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.WalRecord;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.StructureArchive;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData.DirectoryEntry;
import com.moepus.sablebettertps.migration.vault.StructureVaultStore;
import com.moepus.sablebettertps.storage.CheckedSubLevelStorage;
import com.moepus.sablebettertps.storage.HoldingGroupAccess;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelTicketInfo;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.storage.HoldingSubLevel;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import dev.ryanhcode.sable.sublevel.storage.holding.GlobalSavedSubLevelPointer;
import dev.ryanhcode.sable.sublevel.storage.holding.SavedSubLevelPointer;
import dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunk;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelData;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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

    static void runStartupRecovery(
            MinecraftServer server,
            StructureVaultStore vaultStore,
            InFlightTransferWal wal
    ) {
        StructureDirectorySavedData directory = StructureDirectorySavedData.getOrCreate(server);
        try {
            InFlightTransferWal.RecoveryPlan plan = wal.scanForRecovery();
            if (!plan.corruptedFiles().isEmpty()) {
                LOGGER.warn("Quarantined {} corrupted migration WAL files", plan.corruptedFiles().size());
            }

            // Rollback incomplete STAGING transactions
            for (WalRecord rec : plan.toRollback()) {
                try {
                    if (rec.operation() == Operation.PACK && rec.archiveId() != null) {
                        vaultStore.deleteActive(rec.archiveId());
                    } else if ((rec.operation() == Operation.TELEPORT || rec.operation() == Operation.UNPACK)
                            && rec.targetDimension() != null) {
                        ServerLevel targetLevel = resolveLevel(server, rec.targetDimension());
                        if (targetLevel != null) {
                            purgeResidualSubLevels(server, targetLevel, rec.subLevelUuids());
                        }
                    }
                    wal.completeRecovery(rec.txId());
                } catch (Throwable ex) {
                    LOGGER.error("Failed rolling back STAGING WAL transaction {}", rec.txId(), ex);
                }
            }

            // Reconcile COMMITTED_PENDING_FLUSH transactions strictly by verifying durable persistence
            for (WalRecord rec : plan.toRollForward()) {
                try {
                    if (rec.operation() == Operation.TELEPORT) {
                        ServerLevel sourceLevel = resolveLevel(server, rec.sourceDimension());
                        ServerLevel targetLevel = resolveLevel(server, rec.targetDimension());
                        boolean targetPersisted = isPersistedInLevel(targetLevel, rec.subLevelUuids());
                        if (targetPersisted) {
                            if (sourceLevel != null) {
                                purgeResidualSubLevels(server, sourceLevel, rec.subLevelUuids());
                            }
                            syncDirectoryForPersistedLevel(targetLevel, rec.subLevelUuids(), directory);
                        } else {
                            if (targetLevel != null) {
                                purgeResidualSubLevels(server, targetLevel, rec.subLevelUuids());
                            }
                            syncDirectoryForPersistedLevel(sourceLevel, rec.subLevelUuids(), directory);
                        }
                    } else if (rec.operation() == Operation.PACK) {
                        ServerLevel sourceLevel = resolveLevel(server, rec.sourceDimension());
                        boolean archiveStored = rec.archiveId() != null && vaultStore.contains(rec.archiveId());
                        if (archiveStored && sourceLevel != null) {
                            purgeResidualSubLevels(server, sourceLevel, rec.subLevelUuids());
                            for (UUID id : rec.subLevelUuids()) {
                                directory.remove(id);
                            }
                        } else {
                            syncDirectoryForPersistedLevel(sourceLevel, rec.subLevelUuids(), directory);
                        }
                    } else if (rec.operation() == Operation.UNPACK && rec.archiveId() != null) {
                        ServerLevel targetLevel = resolveLevel(server, rec.targetDimension());
                        boolean targetPersisted = isPersistedInLevel(targetLevel, rec.subLevelUuids());
                        if (targetPersisted) {
                            vaultStore.finalizeUnlinked(rec.archiveId());
                            syncDirectoryForPersistedLevel(targetLevel, rec.subLevelUuids(), directory);
                        } else {
                            vaultStore.rollbackUnlink(rec.archiveId());
                            for (UUID id : rec.subLevelUuids()) {
                                directory.remove(id);
                            }
                        }
                    }
                    wal.completeRecovery(rec.txId());
                } catch (Throwable ex) {
                    LOGGER.error("Failed reconciling WAL transaction {}", rec.txId(), ex);
                }
            }

            // Reconcile any orphaned .dat.unlinking files without a WAL by checking actual dimension persistence
            for (UUID unlinkingId : vaultStore.listUnlinkingArchives()) {
                try {
                    Optional<StructureArchive> opt = vaultStore.tryLoadUnlinking(unlinkingId);
                    if (opt.isEmpty()) {
                        vaultStore.finalizeUnlinked(unlinkingId);
                        continue;
                    }
                    List<UUID> subIds = opt.get().subLevelUuids();
                    ServerLevel persistedIn = findPersistedLevel(server, subIds);
                    if (persistedIn != null) {
                        vaultStore.finalizeUnlinked(unlinkingId);
                        syncDirectoryForPersistedLevel(persistedIn, subIds, directory);
                    } else {
                        vaultStore.rollbackUnlink(unlinkingId);
                        for (UUID id : subIds) {
                            directory.remove(id);
                        }
                    }
                } catch (Throwable ex) {
                    LOGGER.error("Failed reconciling orphaned unlinking archive {}", unlinkingId, ex);
                }
            }
        } catch (IOException ex) {
            LOGGER.error("Failed scanning migration WAL for startup recovery", ex);
        }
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

    /**
     * Checks whether every sub-level in {@code uuids} is actually persisted in {@code level}'s
     * container, holding chunk map, or on-disk {@code .slvlr} storage (never trusting the overworld
     * directory or force-load ticket tables).
     */
    static boolean isPersistedInLevel(@Nullable ServerLevel level, List<UUID> uuids) {
        if (level == null || uuids.isEmpty()) {
            return false;
        }
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) {
            return false;
        }
        var holdingMap = container.getHoldingChunkMap();
        SubLevelStorage storage = holdingMap.getStorage();
        CheckedSubLevelStorage checkedStorage =
                storage instanceof CheckedSubLevelStorage checked ? checked : null;
        Set<UUID> rawDiskIds = null;

        for (UUID id : uuids) {
            if (container.getSubLevel(id) != null || holdingMap.getHoldingSubLevel(id) != null) {
                continue;
            }
            if (checkedStorage != null) {
                if (checkedStorage.sablebettertps$coordinator().isKnownAbsent(id)) {
                    return false;
                }
                continue;
            }
            if (storage == null) {
                return false;
            }
            if (rawDiskIds == null) {
                rawDiskIds = scanRawSubLevelUuids(storage);
            }
            if (!rawDiskIds.contains(id)) {
                return false;
            }
        }
        return true;
    }

    static Set<UUID> scanRawSubLevelUuids(SubLevelStorage storage) {
        var found = new HashSet<UUID>();
        Path folder = storage.getFolder();
        if (folder == null || !Files.isDirectory(folder)) {
            return found;
        }
        try (var stream = Files.newDirectoryStream(folder, "r.*.*.slvlr")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                String[] parts = name.split("\\.");
                if (parts.length != 4) {
                    continue;
                }
                int regionX;
                int regionZ;
                try {
                    regionX = Integer.parseInt(parts[1]);
                    regionZ = Integer.parseInt(parts[2]);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                int baseChunkX = regionX << 5;
                int baseChunkZ = regionZ << 5;
                for (int dz = 0; dz < 32; dz++) {
                    for (int dx = 0; dx < 32; dx++) {
                        ChunkPos cp = new ChunkPos(baseChunkX + dx, baseChunkZ + dz);
                        SubLevelHoldingChunk hc = storage.attemptLoadHoldingChunk(cp);
                        if (hc == null || hc.getSubLevelPointers().isEmpty()) {
                            continue;
                        }
                        for (SavedSubLevelPointer ptr : hc.getSubLevelPointers()) {
                            SubLevelData data = storage.attemptLoadSubLevel(cp, ptr);
                            if (data != null && data.uuid() != null) {
                                found.add(data.uuid());
                            }
                        }
                    }
                }
            }
        } catch (IOException ex) {
            LOGGER.warn("Failed scanning raw sublevel storage folder {}", folder, ex);
        }
        return found;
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

    private static @Nullable ServerLevel findPersistedLevel(MinecraftServer server, List<UUID> uuids) {
        for (ServerLevel level : server.getAllLevels()) {
            if (isPersistedInLevel(level, uuids)) {
                return level;
            }
        }
        return null;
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

    private static void purgeResidualSubLevels(MinecraftServer server, ServerLevel level, List<UUID> uuids) {
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) {
            return;
        }
        StructureDirectorySavedData directory = StructureDirectorySavedData.getOrCreate(server);
        boolean removedAny = false;
        for (UUID id : uuids) {
            SubLevel live = container.getSubLevel(id);
            if (live == null) {
                tryLoadUnloadedSubLevel(server, level, container, id);
                live = container.getSubLevel(id);
            }
            if (live instanceof ServerSubLevel sub && !sub.isRemoved()) {
                container.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
                removedAny = true;
            }
            directory.remove(id);
        }
        if (removedAny) {
            container.getHoldingChunkMap().saveAll();
        }
    }
}

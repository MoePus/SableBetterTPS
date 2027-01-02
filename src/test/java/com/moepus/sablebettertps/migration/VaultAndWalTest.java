package com.moepus.sablebettertps.migration;

import com.moepus.sablebettertps.api.migration.StructureSummary;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.Operation;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.RecoveryPlan;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.State;
import com.moepus.sablebettertps.migration.vault.InFlightTransferWal.WalRecord;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchiveCorruptedException;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedChunk;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedPlotOrigin;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedSubLevel;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.StructureArchive;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData;
import com.moepus.sablebettertps.migration.vault.StructureDirectorySavedData.DirectoryEntry;
import com.moepus.sablebettertps.migration.vault.StructureVaultStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class VaultAndWalTest {
    @TempDir
    Path tempDir;

    private static StructureArchive sampleArchive(UUID archiveId, UUID rootUuid, UUID childUuid) {
        var sectionNeg4 = new CompoundTag();
        sectionNeg4.putString("kind", "neg4");
        var section0 = new CompoundTag();
        section0.putString("kind", "zero");
        var section12 = new CompoundTag();
        section12.putString("kind", "twelve");

        var be = new CompoundTag();
        be.putString("id", "minecraft:chest");
        be.putInt("x", 20480005);
        be.putInt("y", 64);
        be.putInt("z", 20480007);

        var blockTick = new CompoundTag();
        blockTick.putString("i", "minecraft:repeater");
        blockTick.putInt("x", 20480005);
        blockTick.putInt("y", 65);
        blockTick.putInt("z", 20480007);
        blockTick.putInt("t", 4);

        var fluidTick = new CompoundTag();
        fluidTick.putString("i", "minecraft:water");
        fluidTick.putInt("x", 20480006);
        fluidTick.putInt("y", 64);
        fluidTick.putInt("z", 20480007);
        fluidTick.putInt("t", 2);

        var chunk = new ArchivedChunk(
                0,
                1,
                Map.of(-4, sectionNeg4, 0, section0, 12, section12),
                List.of(be),
                List.of(blockTick),
                List.of(fluidTick)
        );

        var pose = new CompoundTag();
        pose.putDouble("x", 120.5);
        pose.putDouble("y", 72.0);
        pose.putDouble("z", -45.25);

        var bounds = new CompoundTag();
        bounds.putDouble("minX", -4.0);
        bounds.putDouble("maxX", 4.0);

        var vel = new CompoundTag();
        vel.putDouble("vx", 1.5);

        var plotEntity = new CompoundTag();
        plotEntity.putString("id", "create:super_glue");
        plotEntity.putUUID("UUID", UUID.randomUUID());

        var modData = new CompoundTag();
        var customMod = new CompoundTag();
        customMod.putInt("frequency", 42);
        modData.put("examplemod", customMod);

        var rootSub = new ArchivedSubLevel(
                rootUuid,
                new ArchivedPlotOrigin(3, -4, 7),
                12,
                384,
                "Airship Hull",
                pose,
                bounds,
                vel,
                null,
                null,
                List.of(childUuid),
                List.of(chunk),
                List.of(plotEntity),
                modData
        );

        var childSub = new ArchivedSubLevel(
                childUuid,
                new ArchivedPlotOrigin(4, 0, 7),
                2,
                48,
                "Rudder",
                pose,
                bounds,
                null,
                null,
                null,
                List.of(rootUuid),
                List.of(),
                List.of(),
                new CompoundTag()
        );

        return new StructureArchive(
                archiveId,
                rootUuid,
                1_700_000_000_000L,
                "Airship Hull",
                432,
                "minecraft:overworld",
                List.of(rootSub, childSub)
        );
    }

    @Test
    void codecRoundTripsArchiveAndPreservesAbsoluteSectionKeys() throws IOException {
        UUID archiveId = UUID.randomUUID();
        UUID rootUuid = UUID.randomUUID();
        UUID childUuid = UUID.randomUUID();
        StructureArchive original = sampleArchive(archiveId, rootUuid, childUuid);

        byte[] encoded = StructureArchiveCodec.encode(original);
        StructureArchive decoded = StructureArchiveCodec.decode(encoded);

        assertEquals(archiveId, decoded.archiveId());
        assertEquals(rootUuid, decoded.rootSubLevelUuid());
        assertEquals(List.of(rootUuid, childUuid), decoded.subLevelUuids());
        assertEquals(432, decoded.totalBlockCount());
        assertEquals("minecraft:overworld", decoded.sourceDimension());
        assertEquals(2, decoded.subLevels().size());

        ArchivedSubLevel root = decoded.subLevels().get(0);
        assertEquals(new ArchivedPlotOrigin(3, -4, 7), root.archivedPlotOrigin());
        assertEquals(12, root.maxSectionY());
        assertEquals(17, root.sectionSpan());
        assertEquals(1, root.chunks().size());

        ArchivedChunk chunk = root.chunks().get(0);
        assertEquals(List.of(-4, 0, 12), new ArrayList<>(chunk.sectionsByAbsY().keySet()));
        assertEquals("neg4", chunk.sectionsByAbsY().get(-4).getString("kind"));
        assertEquals("zero", chunk.sectionsByAbsY().get(0).getString("kind"));
        assertEquals("twelve", chunk.sectionsByAbsY().get(12).getString("kind"));
        assertEquals(1, chunk.blockEntities().size());
        assertEquals(1, chunk.blockTicks().size());
        assertEquals(1, chunk.fluidTicks().size());
        assertEquals(1, root.plotEntities().size());
        assertEquals(42, root.modData().getCompound("examplemod").getInt("frequency"));
    }

    @Test
    void codecRejectsCorruptedSha256TruncatedAndTrailingArchives() throws IOException {
        byte[] valid = StructureArchiveCodec.encode(sampleArchive(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));

        // Flip 1 bit in compressed payload.
        byte[] flippedPayload = valid.clone();
        flippedPayload[flippedPayload.length - 1] ^= 0x01;
        assertThrows(ArchiveCorruptedException.class, () -> StructureArchiveCodec.decode(flippedPayload));

        // Flip 1 bit in SHA-256 header.
        byte[] flippedHash = valid.clone();
        flippedHash[10] ^= 0x40;
        assertThrows(ArchiveCorruptedException.class, () -> StructureArchiveCodec.decode(flippedHash));

        // Wrong magic.
        byte[] badMagic = valid.clone();
        badMagic[0] ^= 0xFF;
        assertThrows(ArchiveCorruptedException.class, () -> StructureArchiveCodec.decode(badMagic));

        // Truncated.
        byte[] truncated = new byte[valid.length - 5];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        assertThrows(ArchiveCorruptedException.class, () -> StructureArchiveCodec.decode(truncated));

        // Trailing garbage.
        byte[] trailing = new byte[valid.length + 1];
        System.arraycopy(valid, 0, trailing, 0, valid.length);
        assertThrows(ArchiveCorruptedException.class, () -> StructureArchiveCodec.decode(trailing));
    }

    @Test
    void vaultEnforcesExistenceOnlyAntiDupeAndLeavesZeroTombstonesAfterSave() throws IOException {
        Path vaultDir = tempDir.resolve("sable_vault");
        Files.createDirectories(vaultDir);
        // Simulate leftover .dat.tmp from an interrupted pack write.
        Path staleTmp = vaultDir.resolve(UUID.randomUUID() + ".dat.tmp");
        Files.write(staleTmp, new byte[]{1, 2, 3});

        StructureVaultStore store = StructureVaultStore.open(vaultDir);
        assertFalse(Files.exists(staleTmp), "Stale .dat.tmp must be cleaned on startup");

        UUID archiveId = UUID.randomUUID();
        StructureArchive archive = sampleArchive(archiveId, UUID.randomUUID(), UUID.randomUUID());
        store.store(archive);

        assertTrue(store.contains(archiveId));
        assertTrue(Files.exists(store.archivePath(archiveId)));
        assertFalse(Files.exists(vaultDir.resolve(archiveId + ".dat.tmp")));
        assertThrows(IOException.class, () -> store.store(archive));

        // First redemption stages unlink and removes from memory index immediately.
        assertTrue(store.stageUnlink(archiveId));
        assertFalse(store.contains(archiveId));
        assertTrue(store.tryLoad(archiveId).isEmpty());
        assertThrows(NoSuchFileException.class, () -> store.load(archiveId));
        assertFalse(Files.exists(store.archivePath(archiveId)));
        assertTrue(Files.exists(store.unlinkingPath(archiveId)));

        // Duplicate tokens 2..100 must all be rejected immediately.
        for (int i = 0; i < 99; i++) {
            assertFalse(store.stageUnlink(archiveId));
        }

        // LevelEvent.Save checkpoint finalizes unlink and leaves zero files / zero tombstones.
        assertTrue(store.finalizeUnlinked(archiveId));
        assertFalse(Files.exists(store.unlinkingPath(archiveId)));
        assertEquals(0, store.activeCount());
        assertTrue(store.listUnlinkingArchives().isEmpty());
        try (var files = Files.list(vaultDir)) {
            assertEquals(0L, files.count(), "Vault directory must contain zero tombstone files");
        }

        // Reopening confirms zero resurrection and zero tombstones.
        StructureVaultStore reopened = StructureVaultStore.open(vaultDir);
        assertFalse(reopened.contains(archiveId));
        assertFalse(reopened.stageUnlink(archiveId));
        assertTrue(reopened.listUnlinkingArchives().isEmpty());
    }

    @Test
    void vaultAndWalRecoverCleanlyFromCrashRollbackAndRollForward() throws IOException {
        Path vaultDir = tempDir.resolve("sable_vault_crash");
        StructureVaultStore store = StructureVaultStore.open(vaultDir);
        InFlightTransferWal wal = InFlightTransferWal.openUnderVault(vaultDir);

        // Case 1: Unpack committed past the commit boundary (.dat.unlinking + COMMITTED_PENDING_FLUSH) before crash.
        UUID unpackArchiveId = UUID.randomUUID();
        UUID unpackSubId = UUID.randomUUID();
        store.store(sampleArchive(unpackArchiveId, unpackSubId, UUID.randomUUID()));
        UUID unpackTxId = UUID.randomUUID();
        wal.beginStaging(unpackTxId, Operation.UNPACK, null, "minecraft:the_nether", unpackArchiveId, List.of(unpackSubId));
        assertTrue(store.stageUnlink(unpackArchiveId));
        wal.markCommittedPendingFlush(unpackTxId);

        // Case 2: Teleport crashed in STAGING before the commit boundary.
        UUID tpTxId = UUID.randomUUID();
        UUID tpSubId = UUID.randomUUID();
        wal.beginStaging(tpTxId, Operation.TELEPORT, "minecraft:overworld", "minecraft:the_end", null, List.of(tpSubId));

        // Case 3: Leftover .wal.tmp and a corrupted .wal file.
        Path staleWalTmp = wal.inFlightDir().resolve(UUID.randomUUID() + ".wal.tmp");
        Files.write(staleWalTmp, new byte[]{9, 8, 7});
        Path corruptWal = wal.inFlightDir().resolve(UUID.randomUUID() + ".wal");
        Files.write(corruptWal, new byte[]{0, 1, 2, 3, 4, 5});

        // Simulate server restart.
        StructureVaultStore restartedStore = StructureVaultStore.open(vaultDir);
        InFlightTransferWal restartedWal = InFlightTransferWal.openUnderVault(vaultDir);
        RecoveryPlan plan = restartedWal.scanForRecovery();

        assertFalse(Files.exists(staleWalTmp));
        assertEquals(1, plan.corruptedFiles().size());
        assertTrue(Files.exists(plan.corruptedFiles().get(0)));
        assertEquals(1, plan.toRollback().size());
        assertEquals(tpTxId, plan.toRollback().get(0).txId());
        assertEquals(State.STAGING, plan.toRollback().get(0).state());

        assertEquals(1, plan.toRollForward().size());
        WalRecord recoveredUnpack = plan.toRollForward().get(0);
        assertEquals(unpackTxId, recoveredUnpack.txId());
        assertEquals(State.COMMITTED_PENDING_FLUSH, recoveredUnpack.state());
        assertEquals(unpackArchiveId, recoveredUnpack.archiveId());
        assertTrue(restartedStore.listUnlinkingArchives().contains(unpackArchiveId));

        // Simulate target dimension did NOT persist: rollback .dat.unlinking -> .dat so ship is conserved.
        assertTrue(restartedStore.rollbackUnlink(unpackArchiveId));
        assertTrue(restartedStore.contains(unpackArchiveId));
        assertEquals(unpackArchiveId, restartedStore.load(unpackArchiveId).archiveId());
        restartedWal.completeRecovery(unpackTxId);
        restartedWal.completeRecovery(tpTxId);

        assertFalse(Files.exists(restartedWal.walPath(unpackTxId)));
        assertFalse(Files.exists(restartedWal.walPath(tpTxId)));
        assertEquals(0, restartedWal.activeCount());
    }

    @Test
    void cleanupFailuresKeepSealedDecisionUntilBothFilesAreGone() throws IOException {
        var store = StructureVaultStore.open(tempDir);
        var wal = InFlightTransferWal.openUnderVault(tempDir);
        UUID tx = UUID.randomUUID(), archive = UUID.randomUUID(), id = UUID.randomUUID();
        store.store(sampleArchive(archive, id, UUID.randomUUID()));
        wal.beginStaging(tx, Operation.UNPACK, null, "minecraft:the_nether", archive, List.of(id));
        assertTrue(store.stageUnlink(archive));
        assertThrows(IOException.class, () -> wal.finishCommit(tx, store));
        wal.markTargetDurable(tx);

        var backup = store.unlinkingPath(archive);
        withDeleteFailure(backup, () -> assertThrows(IOException.class, () -> wal.finishCommit(tx, store)));
        assertTrue(store.listUnlinkingArchives().contains(archive));
        assertTrue(wal.intersects(java.util.Set.of(id), java.util.Set.of()));
        assertTrue(wal.intersects(java.util.Set.of(), java.util.Set.of(archive)));
        assertEquals(State.TARGET_DURABLE, InFlightTransferWal.decode(Files.readAllBytes(wal.walPath(tx))).state());

        withDeleteFailure(wal.walPath(tx), () -> assertThrows(IOException.class, () -> wal.finishCommit(tx, store)));
        assertFalse(Files.exists(backup));
        assertTrue(wal.intersects(java.util.Set.of(id), java.util.Set.of()));
        var reopened = InFlightTransferWal.openUnderVault(tempDir);
        assertEquals(State.TARGET_DURABLE, reopened.scanForRecovery().toRollForward().getFirst().state());
        reopened.finishCommit(tx, store);
        assertEquals(0, reopened.activeCount());
        assertFalse(Files.exists(wal.walPath(tx)));
    }

    static void withDeleteFailure(Path path, Runnable action) throws IOException {
        if (java.io.File.separatorChar == 92) {
            try (var ignored = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ,
                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                action.run();
            }
            return;
        }
        var saved = Files.move(path, path.resolveSibling(path.getFileName() + ".saved"));
        var blocker = Files.createFile(Files.createDirectory(path).resolve("busy"));
        try {
            action.run();
        } finally {
            Files.delete(blocker);
            Files.delete(path);
            Files.move(saved, path);
        }
    }

    @Test
    void directorySupportsO1QueriesZeroAllocVisitAndNbtRoundTrip() {
        var dir = new StructureDirectorySavedData();
        UUID shipA = UUID.randomUUID();
        UUID shipB = UUID.randomUUID();

        assertFalse(dir.hasAnyStoredStructures(Level.OVERWORLD));
        assertFalse(dir.isLive(shipA));

        dir.upsert(new DirectoryEntry(
                shipA, Level.OVERWORLD, 10, 64, 20, 5, 60, 15, 15, 70, 25,
                "Frigate", 200, true, List.of(shipB)
        ));
        dir.upsert(new DirectoryEntry(
                shipB, Level.OVERWORLD, 14, 64, 20, 12, 62, 18, 16, 66, 22,
                "Turret", 32, true, List.of(shipA)
        ));

        assertTrue(dir.hasAnyStoredStructures(Level.OVERWORLD));
        assertFalse(dir.hasAnyStoredStructures(Level.NETHER));
        assertTrue(dir.isLive(shipA));
        assertTrue(dir.isLive(shipB));
        assertEquals(2, dir.countInDimension(Level.OVERWORLD));

        // Early-stopping visitor stops after 1st element and reuses cached StructureSummary instance.
        var firstPass = new ArrayList<StructureSummary>();
        dir.forEachStructure(Level.OVERWORLD, summary -> {
            firstPass.add(summary);
            return false;
        });
        assertEquals(1, firstPass.size());

        var secondPass = new ArrayList<StructureSummary>();
        dir.forEachStructure(Level.OVERWORLD, summary -> {
            secondPass.add(summary);
            return false;
        });
        assertSame(firstPass.get(0), secondPass.get(0), "Cached StructureSummary should be reused without allocation");

        // setLoaded short-circuits when unchanged and reuses immutable explicitConnectedUuids list on transition.
        DirectoryEntry beforeLoaded = dir.get(shipA);
        assertTrue(dir.setLoaded(shipA, true));
        assertSame(beforeLoaded, dir.get(shipA));
        assertTrue(dir.setLoaded(shipA, false));
        DirectoryEntry afterUnloaded = dir.get(shipA);
        assertFalse(afterUnloaded.loaded());
        assertSame(beforeLoaded.explicitConnectedUuids(), afterUnloaded.explicitConnectedUuids());
        assertTrue(dir.setLoaded(shipA, true));

        // Move shipA to Nether.
        dir.upsert(new DirectoryEntry(
                shipA, Level.NETHER, 100, 80, 200, 95, 76, 195, 105, 86, 205,
                "Frigate", 200, true, List.of(shipB)
        ));
        assertEquals(1, dir.countInDimension(Level.OVERWORLD));
        assertEquals(1, dir.countInDimension(Level.NETHER));
        assertTrue(dir.hasAnyStoredStructures(Level.NETHER));

        // NBT round-trip.
        CompoundTag saved = dir.save(new CompoundTag(), null);
        StructureDirectorySavedData loaded = StructureDirectorySavedData.load(saved, null);
        assertEquals(2, loaded.size());
        assertTrue(loaded.isLive(shipA));
        assertTrue(loaded.isLive(shipB));
        assertEquals(Level.NETHER, loaded.get(shipA).dimension());
        assertFalse(loaded.get(shipA).loaded(), "Loaded flag resets to false until runtime attaches sub-level");
        assertEquals(List.of(shipB), loaded.get(shipA).explicitConnectedUuids());

        // Removal cleans index and O(1) presence.
        assertTrue(loaded.remove(shipA));
        assertFalse(loaded.isLive(shipA));
        assertFalse(loaded.hasAnyStoredStructures(Level.NETHER));
    }
}

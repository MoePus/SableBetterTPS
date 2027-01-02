// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.vault;

import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.StructureArchive;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Existence-only, tombstone-free server-side vault for packed structures.
 *
 * <p>Active archives reside at {@code <vaultDir>/<archiveId>.dat}. Unpacking consumes an archive
 * in two durable steps:
 * <ol>
 *   <li>{@link #stageUnlink(UUID)} immediately removes the archive ID from the in-memory active
 *       index (preventing duplicate token redemption with zero window) and atomically renames
 *       {@code <archiveId>.dat} to {@code <archiveId>.dat.unlinking}.</li>
 *   <li>After the target group commits, {@link #finalizeUnlinked(UUID)}
 *       physically deletes {@code <archiveId>.dat.unlinking}, leaving zero tombstones behind.</li>
 * </ol>
 *
 * <p>In-flight recovery follows the durable WAL decision, not the later
 * presence of a ship which may already have been deliberately dismantled.
 */
public final class StructureVaultStore {
    public static final String ARCHIVE_SUFFIX = ".dat";
    public static final String UNLINKING_SUFFIX = ".dat.unlinking";
    public static final String TEMP_SUFFIX = ".dat.tmp";

    private final Path vaultDir;
    private final Set<UUID> activeArchives = new HashSet<>();
    private final Set<UUID> unlinkingArchives = new HashSet<>();

    private StructureVaultStore(Path vaultDir) {
        this.vaultDir = Objects.requireNonNull(vaultDir, "vaultDir");
    }

    public static StructureVaultStore open(Path vaultDir) throws IOException {
        var store = new StructureVaultStore(vaultDir);
        store.initialize();
        return store;
    }

    public Path archivePath(UUID archiveId) {
        Objects.requireNonNull(archiveId, "archiveId");
        return vaultDir.resolve(archiveId + ARCHIVE_SUFFIX);
    }

    public Path unlinkingPath(UUID archiveId) {
        Objects.requireNonNull(archiveId, "archiveId");
        return vaultDir.resolve(archiveId + UNLINKING_SUFFIX);
    }

    private synchronized void initialize() throws IOException {
        Files.createDirectories(vaultDir);
        activeArchives.clear();
        unlinkingArchives.clear();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(vaultDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (name.endsWith(TEMP_SUFFIX)) {
                    VaultFileOps.deleteDurable(entry);
                } else if (name.endsWith(UNLINKING_SUFFIX)) {
                    UUID id = parseUuidPrefix(name, UNLINKING_SUFFIX);
                    if (id != null) {
                        unlinkingArchives.add(id);
                    }
                } else if (name.endsWith(ARCHIVE_SUFFIX)) {
                    UUID id = parseUuidPrefix(name, ARCHIVE_SUFFIX);
                    if (id != null) {
                        activeArchives.add(id);
                    }
                }
            }
        }
    }

    public synchronized boolean contains(UUID archiveId) {
        Objects.requireNonNull(archiveId, "archiveId");
        return activeArchives.contains(archiveId);
    }

    /** Missing is terminal for claim holders. An orphan or an unreadable path is not proof of absence. */
    public synchronized boolean unlinkPending(UUID archiveId) {
        return unlinkingArchives.contains(archiveId)
                || !activeArchives.contains(archiveId) && !Files.notExists(unlinkingPath(archiveId));
    }

    public synchronized Set<UUID> listActiveArchives() {
        return Set.copyOf(activeArchives);
    }

    public synchronized int activeCount() {
        return activeArchives.size();
    }

    public synchronized Set<UUID> listUnlinkingArchives() {
        return Collections.unmodifiableSet(new HashSet<>(unlinkingArchives));
    }

    /**
     * Atomically persists a new structure archive via {@code .dat.tmp -> ATOMIC_MOVE -> .dat}
     * and registers it in the in-memory active index.
     */
    public synchronized void store(StructureArchive archive) throws IOException {
        Objects.requireNonNull(archive, "archive");
        UUID id = archive.archiveId();
        if (activeArchives.contains(id) || unlinkingArchives.contains(id)) {
            throw new IOException("Archive already exists in vault: " + id);
        }
        Path target = archivePath(id);
        if (Files.exists(target) || Files.exists(unlinkingPath(id))) {
            throw new IOException("Archive file already exists on disk: " + id);
        }

        byte[] encoded = StructureArchiveCodec.encode(archive);
        VaultFileOps.writeAtomic(target, encoded);
        activeArchives.add(id);
    }

    /**
     * Loads and SHA-256 verifies an active archive without consuming it.
     */
    public synchronized Optional<StructureArchive> tryLoad(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        if (!activeArchives.contains(archiveId)) {
            return Optional.empty();
        }
        Path path = archivePath(archiveId);
        if (Files.notExists(path)) {
            activeArchives.remove(archiveId);
            return Optional.empty();
        }
        byte[] raw = Files.readAllBytes(path);
        return Optional.of(StructureArchiveCodec.decode(raw));
    }

    /**
     * Loads and SHA-256 verifies an active archive, throwing {@link NoSuchFileException} if absent.
     */
    public synchronized StructureArchive load(UUID archiveId) throws IOException {
        return tryLoad(archiveId).orElseThrow(() -> new NoSuchFileException("Archive not found in vault: " + archiveId));
    }

    /**
     * Loads an archive currently in the {@code .dat.unlinking} state (for crash recovery inspection).
     */
    public synchronized Optional<StructureArchive> tryLoadUnlinking(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        Path path = unlinkingPath(archiveId);
        if (Files.notExists(path)) {
            unlinkingArchives.remove(archiveId);
            return Optional.empty();
        }
        byte[] raw = Files.readAllBytes(path);
        return Optional.of(StructureArchiveCodec.decode(raw));
    }

    /**
     * Atomically consumes an active archive on unpack commit: removes it from the in-memory active
     * index immediately and renames {@code <archiveId>.dat} to {@code <archiveId>.dat.unlinking}.
     *
     * @return {@code true} if the archive was active and is now staged for unlink; {@code false} if
     *         the archive did not exist or was already consumed.
     */
    public synchronized boolean stageUnlink(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        if (!activeArchives.remove(archiveId)) {
            return false;
        }
        Path active = archivePath(archiveId);
        Path unlinking = unlinkingPath(archiveId);
        if (Files.notExists(active)) {
            return false;
        }
        try {
            VaultFileOps.moveAtomic(active, unlinking);
            unlinkingArchives.add(archiveId);
            return true;
        } catch (IOException ex) {
            if (Files.exists(active)) {
                activeArchives.add(archiveId);
            }
            throw ex;
        }
    }

    /**
     * Physically deletes {@code <archiveId>.dat.unlinking} after the checkpoint save confirms
     * target-dimension persistence. Leaves zero tombstone files or in-memory entries.
     */
    public synchronized boolean finalizeUnlinked(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        Path unlinking = unlinkingPath(archiveId);
        boolean existed = VaultFileOps.deleteDurable(unlinking);
        return unlinkingArchives.remove(archiveId) || existed;
    }

    /**
     * Restores {@code <archiveId>.dat.unlinking} back to {@code <archiveId>.dat} and re-registers
     * it in the active index during crash recovery when the target dimension was not persisted.
     */
    public synchronized boolean rollbackUnlink(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        Path unlinking = unlinkingPath(archiveId);
        Path active = archivePath(archiveId);
        if (Files.notExists(unlinking)) {
            unlinkingArchives.remove(archiveId);
            return false;
        }
        VaultFileOps.moveAtomic(unlinking, active);
        unlinkingArchives.remove(archiveId);
        activeArchives.add(archiveId);
        return true;
    }

    /**
     * Permanently deletes an active archive (used for rollback of an uncommitted pack or explicit
     * administrative vault cleanup).
     */
    public synchronized boolean deleteActive(UUID archiveId) throws IOException {
        Objects.requireNonNull(archiveId, "archiveId");
        boolean existed = VaultFileOps.deleteDurable(archivePath(archiveId));
        return activeArchives.remove(archiveId) || existed;
    }

    private static UUID parseUuidPrefix(String fileName, String suffix) {
        String raw = fileName.substring(0, fileName.length() - suffix.length());
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.vault;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Checkpoint-bound transient write-ahead log stored under {@code world/sable_vault/in_flight/<txId>.wal}.
 *
 * <p>STAGING is reversible. TARGET_DURABLE seals a group after its storage commit and
 * before source removal. COMMITTED_PENDING_FLUSH covers PACK and pre-barrier records.
 */
public final class InFlightTransferWal {
    public static final int MAGIC = 0x5342574C;
    public static final int FORMAT_VERSION = 1;
    public static final String WAL_SUFFIX = ".wal";
    public static final String TEMP_SUFFIX = ".wal.tmp";
    public static final String CORRUPT_SUFFIX = ".corrupt";

    private static final int SHA256_BYTES = 32;
    private static final int HEADER_BYTES = 4 + 4 + SHA256_BYTES + 4;

    public enum State {
        STAGING,
        COMMITTED_PENDING_FLUSH,
        // Append only: ordinal 0 and 1 are already on disk.
        TARGET_DURABLE
    }

    public enum Operation {
        TELEPORT,
        PACK,
        UNPACK
    }

    public record WalRecord(
            UUID txId,
            Operation operation,
            State state,
            @Nullable String sourceDimension,
            @Nullable String targetDimension,
            @Nullable UUID archiveId,
            List<UUID> subLevelUuids,
            long createdEpochMillis
    ) {
        public WalRecord {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(subLevelUuids, "subLevelUuids");
            subLevelUuids = List.copyOf(subLevelUuids);
        }

        public boolean conflicts(Set<UUID> members, Set<UUID> archives) {
            return archiveId != null && archives.contains(archiveId)
                    || !Collections.disjoint(members, subLevelUuids);
        }

        public WalRecord withState(State nextState) {
            return new WalRecord(
                    txId,
                    operation,
                    nextState,
                    sourceDimension,
                    targetDimension,
                    archiveId,
                    subLevelUuids,
                    createdEpochMillis
            );
        }
    }

    public record RecoveryPlan(
            List<WalRecord> toRollback,
            List<WalRecord> toRollForward,
            List<Path> corruptedFiles
    ) {
        public RecoveryPlan {
            toRollback = List.copyOf(toRollback);
            toRollForward = List.copyOf(toRollForward);
            corruptedFiles = List.copyOf(corruptedFiles);
        }
    }

    private final Path inFlightDir;
    private final Map<UUID, WalRecord> activeTx = new HashMap<>();

    private InFlightTransferWal(Path inFlightDir) {
        this.inFlightDir = Objects.requireNonNull(inFlightDir, "inFlightDir");
    }

    public static InFlightTransferWal open(Path inFlightDir) throws IOException {
        Files.createDirectories(inFlightDir);
        return new InFlightTransferWal(inFlightDir);
    }

    public static InFlightTransferWal openUnderVault(Path vaultDir) throws IOException {
        return open(Objects.requireNonNull(vaultDir, "vaultDir").resolve("in_flight"));
    }

    public Path inFlightDir() {
        return inFlightDir;
    }

    public Path walPath(UUID txId) {
        Objects.requireNonNull(txId, "txId");
        return inFlightDir.resolve(txId + WAL_SUFFIX);
    }

    public synchronized int activeCount() {
        return activeTx.size();
    }

    public synchronized List<WalRecord> pending() {
        return List.copyOf(activeTx.values());
    }

    public synchronized boolean intersects(Set<UUID> members, Set<UUID> archives) {
        for (var rec : activeTx.values()) {
            if (rec.conflicts(members, archives)) return true;
        }
        return false;
    }

    public synchronized WalRecord beginStaging(
            UUID txId,
            Operation operation,
            @Nullable String sourceDimension,
            @Nullable String targetDimension,
            @Nullable UUID archiveId,
            List<UUID> subLevelUuids
    ) throws IOException {
        Objects.requireNonNull(txId, "txId");
        if (activeTx.containsKey(txId)) {
            throw new IOException("Transaction already active in WAL: " + txId);
        }
        var record = new WalRecord(
                txId,
                operation,
                State.STAGING,
                sourceDimension,
                targetDimension,
                archiveId,
                subLevelUuids,
                System.currentTimeMillis()
        );
        VaultFileOps.writeAtomic(walPath(txId), encode(record));
        activeTx.put(txId, record);
        return record;
    }

    public synchronized WalRecord markCommittedPendingFlush(UUID txId) throws IOException {
        return transition(txId, State.COMMITTED_PENDING_FLUSH);
    }

    public synchronized WalRecord markTargetDurable(UUID txId) throws IOException {
        return transition(txId, State.TARGET_DURABLE);
    }

    private WalRecord transition(UUID txId, State state) throws IOException {
        var current = activeTx.get(txId);
        if (current == null) throw new IOException("Unknown transaction in WAL: " + txId);
        if (current.state() == state) return current;
        if (current.state() == State.TARGET_DURABLE || state == State.TARGET_DURABLE && current.targetDimension() == null) {
            throw new IOException("Invalid WAL transition for " + txId);
        }
        var next = current.withState(state);
        VaultFileOps.writeAtomic(walPath(txId), encode(next));
        activeTx.put(txId, next);
        return next;
    }

    /** A failed unlink must leave the sealed WAL on disk and in the migration gate. */
    public synchronized void finishCommit(UUID txId, StructureVaultStore store) throws IOException {
        var record = activeTx.get(txId);
        if (record == null || record.state() == State.STAGING
                || record.operation() != Operation.PACK && record.state() != State.TARGET_DURABLE) {
            throw new IOException("Unconfirmed migration " + txId);
        }
        if (record.operation() == Operation.UNPACK) store.finalizeUnlinked(record.archiveId());
        completeRecovery(txId);
    }

    /**
     * Scans the WAL directory on startup, cleans up incomplete {@code .wal.tmp} files, quarantines
     * corrupted WAL files, and partitions valid records into rollback ({@link State#STAGING}) and
     * roll-forward queues.
     */
    public synchronized RecoveryPlan scanForRecovery() throws IOException {
        Files.createDirectories(inFlightDir);
        activeTx.clear();

        var toRollback = new ArrayList<WalRecord>();
        var toRollForward = new ArrayList<WalRecord>();
        var corrupted = new ArrayList<Path>();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(inFlightDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (name.endsWith(TEMP_SUFFIX)) {
                    VaultFileOps.deleteDurable(entry);
                    continue;
                }
                if (!name.endsWith(WAL_SUFFIX)) {
                    continue;
                }
                byte[] raw = Files.readAllBytes(entry); // I/O failure is not corruption
                try {
                    WalRecord record = decode(raw);
                    activeTx.put(record.txId(), record);
                    if (record.state() == State.STAGING) {
                        toRollback.add(record);
                    } else {
                        toRollForward.add(record);
                    }
                } catch (IOException ex) {
                    Path quarantined = entry.resolveSibling(name + CORRUPT_SUFFIX);
                    VaultFileOps.moveAtomic(entry, quarantined);
                    corrupted.add(quarantined);
                }
            }
        }
        return new RecoveryPlan(toRollback, toRollForward, corrupted);
    }

    /**
     * Deletes a recovered WAL record once startup compensation has completed.
     */
    public synchronized void completeRecovery(UUID txId) throws IOException {
        Objects.requireNonNull(txId, "txId");
        VaultFileOps.deleteDurable(walPath(txId));
        activeTx.remove(txId);
    }

    public static byte[] encode(WalRecord record) throws IOException {
        Objects.requireNonNull(record, "record");
        var payloadBytes = new ByteArrayOutputStream(128);
        try (var out = new DataOutputStream(payloadBytes)) {
            writeUuid(out, record.txId());
            out.writeByte(record.operation().ordinal());
            out.writeByte(record.state().ordinal());
            writeNullableUtf(out, record.sourceDimension());
            writeNullableUtf(out, record.targetDimension());
            out.writeBoolean(record.archiveId() != null);
            if (record.archiveId() != null) {
                writeUuid(out, record.archiveId());
            }
            out.writeLong(record.createdEpochMillis());
            out.writeInt(record.subLevelUuids().size());
            for (UUID id : record.subLevelUuids()) {
                writeUuid(out, id);
            }
        }
        byte[] payload = payloadBytes.toByteArray();
        byte[] digest = VaultFileOps.sha256(FORMAT_VERSION, payload);

        var outBytes = new ByteArrayOutputStream(HEADER_BYTES + payload.length);
        try (var out = new DataOutputStream(outBytes)) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.write(digest);
            out.writeInt(payload.length);
            out.write(payload);
        }
        return outBytes.toByteArray();
    }

    public static WalRecord decode(byte[] raw) throws IOException {
        Objects.requireNonNull(raw, "raw");
        if (raw.length < HEADER_BYTES) {
            throw new IOException("Truncated WAL header: " + raw.length + " bytes");
        }
        int magic;
        int version;
        byte[] storedDigest = new byte[SHA256_BYTES];
        int payloadLength;
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            magic = in.readInt();
            version = in.readInt();
            in.readFully(storedDigest);
            payloadLength = in.readInt();
        } catch (EOFException ex) {
            throw new IOException("Unexpected EOF while reading WAL header", ex);
        }

        if (magic != MAGIC) {
            throw new IOException("Invalid WAL magic: 0x" + Integer.toHexString(magic));
        }
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported WAL version: " + version);
        }
        if (payloadLength < 0 || raw.length - HEADER_BYTES != payloadLength) {
            throw new IOException("WAL payload length mismatch");
        }

        byte[] payload = new byte[payloadLength];
        System.arraycopy(raw, HEADER_BYTES, payload, 0, payloadLength);
        byte[] actualDigest = VaultFileOps.sha256(version, payload);
        if (!MessageDigest.isEqual(storedDigest, actualDigest)) {
            throw new IOException("WAL SHA-256 checksum mismatch");
        }

        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            UUID txId = readUuid(in);
            int opOrd = in.readUnsignedByte();
            int stateOrd = in.readUnsignedByte();
            Operation[] ops = Operation.values();
            State[] states = State.values();
            if (opOrd >= ops.length || stateOrd >= states.length) {
                throw new IOException("Invalid WAL enum ordinal");
            }
            String srcDim = readNullableUtf(in);
            String dstDim = readNullableUtf(in);
            UUID archiveId = in.readBoolean() ? readUuid(in) : null;
            long created = in.readLong();
            int count = in.readInt();
            if (count < 0 || count > payloadLength / 16) {
                throw new IOException("Invalid WAL sub-level UUID count: " + count);
            }
            var ids = new ArrayList<UUID>(count);
            for (int i = 0; i < count; i++) {
                ids.add(readUuid(in));
            }
            if (in.read() != -1) {
                throw new IOException("Trailing bytes in WAL payload");
            }
            return new WalRecord(txId, ops[opOrd], states[stateOrd], srcDim, dstDim, archiveId, ids, created);
        }
    }

    private static void writeUuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    private static void writeNullableUtf(DataOutputStream out, @Nullable String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeUTF(value);
        }
    }

    private static @Nullable String readNullableUtf(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}

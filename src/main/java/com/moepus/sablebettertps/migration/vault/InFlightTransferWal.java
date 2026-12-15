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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Checkpoint-bound transient write-ahead log stored under {@code world/sable_vault/in_flight/<txId>.wal}.
 *
 * <p>Records transition from {@link State#STAGING} (written before target staging) to
 * {@link State#COMMITTED_PENDING_FLUSH} (written at the non-rollback commit boundary). Once
 * {@link #onDimensionSaved(String)} confirms that every affected dimension has completed a save
 * checkpoint, the WAL file is physically deleted so no historical transaction log accumulates.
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
        COMMITTED_PENDING_FLUSH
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

        public Set<String> affectedDimensions() {
            var dims = new HashSet<String>(2);
            if (sourceDimension != null) {
                dims.add(sourceDimension);
            }
            if (targetDimension != null) {
                dims.add(targetDimension);
            }
            return Collections.unmodifiableSet(dims);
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

    private static final class TrackedTx {
        WalRecord record;
        final Set<String> flushedDimensions = new HashSet<>(2);

        TrackedTx(WalRecord record) {
            this.record = record;
        }
    }

    private final Path inFlightDir;
    private final Map<UUID, TrackedTx> activeTx = new HashMap<>();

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
        activeTx.put(txId, new TrackedTx(record));
        return record;
    }

    public synchronized WalRecord markCommittedPendingFlush(UUID txId) throws IOException {
        Objects.requireNonNull(txId, "txId");
        TrackedTx tracked = activeTx.get(txId);
        if (tracked == null) {
            throw new IOException("Unknown transaction in WAL: " + txId);
        }
        if (tracked.record.state() == State.COMMITTED_PENDING_FLUSH) {
            return tracked.record;
        }
        WalRecord committed = tracked.record.withState(State.COMMITTED_PENDING_FLUSH);
        VaultFileOps.writeAtomic(walPath(txId), encode(committed));
        tracked.record = committed;
        tracked.flushedDimensions.clear();
        return committed;
    }

    public synchronized void abortAndDelete(UUID txId) throws IOException {
        Objects.requireNonNull(txId, "txId");
        activeTx.remove(txId);
        VaultFileOps.deleteDurable(walPath(txId));
    }

    /**
     * Records that {@code dimensionId} has completed a checkpoint save. Any
     * {@link State#COMMITTED_PENDING_FLUSH} transaction whose affected dimensions have all saved
     * is physically deleted from disk and returned so the caller can finalize staged vault unlinks.
     */
    public synchronized List<WalRecord> onDimensionSaved(String dimensionId) throws IOException {
        Objects.requireNonNull(dimensionId, "dimensionId");
        if (activeTx.isEmpty()) {
            return List.of();
        }
        var completed = new ArrayList<WalRecord>();
        var toRemove = new ArrayList<UUID>();
        for (var entry : activeTx.entrySet()) {
            TrackedTx tracked = entry.getValue();
            WalRecord rec = tracked.record;
            if (rec.state() != State.COMMITTED_PENDING_FLUSH) {
                continue;
            }
            Set<String> affected = rec.affectedDimensions();
            if (affected.contains(dimensionId)) {
                tracked.flushedDimensions.add(dimensionId);
            }
            if (tracked.flushedDimensions.containsAll(affected)) {
                VaultFileOps.deleteDurable(walPath(rec.txId()));
                completed.add(rec);
                toRemove.add(rec.txId());
            }
        }
        for (UUID id : toRemove) {
            activeTx.remove(id);
        }
        return completed;
    }

    /**
     * Scans the WAL directory on startup, cleans up incomplete {@code .wal.tmp} files, quarantines
     * corrupted WAL files, and partitions valid records into rollback ({@link State#STAGING}) and
     * roll-forward ({@link State#COMMITTED_PENDING_FLUSH}) queues.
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
                try {
                    WalRecord record = decode(Files.readAllBytes(entry));
                    activeTx.put(record.txId(), new TrackedTx(record));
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
        activeTx.remove(txId);
        VaultFileOps.deleteDurable(walPath(txId));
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

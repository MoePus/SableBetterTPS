// Formal-Spec: formal/tla/CheckpointSave.tla sha256:8a9f26c88575b494a4f223b3c0eb840cfe791c9235a4598e6782ffa901fae41d
// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
// Formal-Spec: formal/SableBetterTpsVerify/TwoPhaseStorage.lean sha256:2e776df03c02a85dcdde8f4a82556fa00770215f093e7ac86d5662f1953f4554
// Formal-Spec: formal/tla/AsyncTwoPhaseStorage.cfg sha256:12e2b46b84b1b1aeb230ad786855c8992f540cf46bff0a5a1cc4ca3338d69bfe
// Formal-Spec: formal/tla/AsyncTwoPhaseStorage.tla sha256:09eee253798ee6be2667fff02dd475672f835b5362eac07984a33fade4f02cab
package com.moepus.sablebettertps.storage;

import com.moepus.sablebettertps.storage.SectorFileStore.Key;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.SableServerConfig;
import dev.ryanhcode.sable.sublevel.storage.holding.*;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelData;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelSerializer;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.nbt.*;
import net.minecraft.world.level.ChunkPos;

public final class SubLevelStorageEngine implements Closeable {
    private record Slot(Key file, int index) {
        Slot(ChunkPos pos, SavedSubLevelPointer p) { this(new Key(pos, p.storageIndex()), p.subLevelIndex()); }
        boolean valid() { return file.shard() >= 0 && index >= 0 && index < 1024; }
    }

    private record Prepared(CompoundTag tag, byte[] encoded, boolean external) {
        static Prepared of(CompoundTag source, boolean copy, int sectorSize) {
            if (source == null) return null;
            var tag = copy ? source.copy() : source;
            if (tag.sizeInBytes() < sectorSize * 64) return new Prepared(tag, null, false);
            try {
                byte[] bytes = SectorFileStore.encode(tag);
                return new Prepared(tag, bytes, bytes.length + 5L > 255L * sectorSize);
            } catch (IOException ex) { throw new UncheckedIOException(ex); }
        }
        SectorFileStore.Payload payload() { return new SectorFileStore.Payload(tag, encoded); }
    }

    private record Entry<T>(long gen, T value) {}
    private record Batch(long gen, Map<Slot, Entry<Prepared>> payloads, Map<Long, Entry<int[]>> indices,
                         CompletableFuture<Void> done) {}
    private record Changes(
            Changes parent,
            Map<Long, int[]> indices,
            Set<Slot> retired,
            Map<Slot, Prepared> payloads,
            Set<Slot> reserved,
            Set<Slot> external) {}

    /** Region-indexed ledger of slot occupancy, owner identities, external sidecar reservations, and unreadable slots. */
    private static final class SlotCatalog {
        private final Set<Slot> sharedSlots = new HashSet<>();
        private final Set<Slot> unowned = new HashSet<>();
        private final Set<Slot> corrupt = new HashSet<>();
        private final Set<Long> loadedRegions = new HashSet<>();
        // A bit survives reservation, payload publication, retirement, and failed clears.
        private final Map<Key, BitSet> occupied = new HashMap<>();
        private final Map<Slot, UUID> owners = new HashMap<>();
        private final Map<UUID, Integer> ownerCounts = new HashMap<>();
        private boolean allRegionsLoaded;
        private long retryFullScanAfterNanos = Long.MIN_VALUE;

        boolean isRegionLoaded(long region) { return loadedRegions.contains(region); }

        void recordRegion(long region, Map<Slot, UUID> payloads, Set<Slot> directSlots,
                          Set<Slot> damagedSlots, Set<Slot> occupiedSlots, Set<Slot> external) {
            sharedSlots.addAll(external);
            unowned.addAll(directSlots);
            corrupt.addAll(damagedSlots);
            payloads.forEach(this::putOwner);
            for (var slot : occupiedSlots) markOccupied(slot);
            loadedRegions.add(region);
        }

        void markOccupied(Slot slot) {
            occupied.computeIfAbsent(slot.file, k -> new BitSet()).set(slot.index);
        }

        boolean isOccupied(Slot slot) {
            var bits = occupied.get(slot.file);
            return bits != null && bits.get(slot.index);
        }

        void putOwner(Slot slot, UUID id) {
            markOccupied(slot);
            UUID prev = owners.put(slot, id);
            if (Objects.equals(prev, id)) return;
            if (prev != null && ownerCounts.merge(prev, -1, Integer::sum) == 0) ownerCounts.remove(prev);
            ownerCounts.merge(id, 1, Integer::sum);
        }

        void releaseSlot(Slot slot) {
            var bits = occupied.get(slot.file);
            if (bits != null) bits.clear(slot.index);
            UUID prev = owners.remove(slot);
            if (prev != null && ownerCounts.merge(prev, -1, Integer::sum) == 0) ownerCounts.remove(prev);
        }

        void unreserveIfUnowned(Slot slot) {
            if (!owners.containsKey(slot)) {
                var bits = occupied.get(slot.file);
                if (bits != null) bits.clear(slot.index);
            }
        }

        UUID ownerOf(Slot slot) { return owners.get(slot); }

        boolean hasOwner(Slot slot) { return owners.containsKey(slot); }

        boolean hasCorruptSlots() { return !corrupt.isEmpty(); }

        boolean isUnwritable(Slot slot) { return unowned.contains(slot) || corrupt.contains(slot); }

        void markUnowned(Slot slot) { unowned.add(slot); }

        void markCorrupt(Slot slot) { corrupt.add(slot); }

        void collectRetiredSlots(Set<UUID> deletedIds, Set<GlobalSavedSubLevelPointer> markers, Set<Slot> out) {
            owners.forEach((slot, id) -> { if (deletedIds.contains(id)) out.add(slot); });
            for (var pointer : markers) {
                var slot = new Slot(pointer.chunkPos(), pointer.local());
                if (!owners.containsKey(slot) && !isUnwritable(slot)) out.add(slot);
            }
        }

        Slot claimFreeSlot(ChunkPos pos, boolean external) {
            var shared = new BitSet();
            if (external) {
                for (var other : sharedSlots) {
                    if (other.file.x() == pos.getRegionX() && other.file.z() == pos.getRegionZ()) shared.set(other.index);
                }
                if (shared.cardinality() == 1024) return null;
            }
            for (int i = 0; i <= Short.MAX_VALUE; i++) {
                var key = new Key(pos, i);
                var bits = occupied.computeIfAbsent(key, k -> new BitSet());
                int slot = bits.nextClearBit(0);
                while (external && slot < 1024 && shared.get(slot)) slot = bits.nextClearBit(slot + 1);
                if (slot < 1024) {
                    bits.set(slot);
                    return new Slot(key, slot);
                }
            }
            return null;
        }

        boolean sharedConflict(Slot slot) {
            return sharedSlots.stream().anyMatch(other -> other.index == slot.index
                    && other.file.x() == slot.file.x() && other.file.z() == slot.file.z() && !other.equals(slot));
        }

        boolean addShared(Slot slot) { return sharedSlots.add(slot); }

        void removeShared(Collection<Slot> slots) { sharedSlots.removeAll(slots); }

        void syncSharedAfterCommit(Slot slot, BitSet externalBits) {
            if (externalBits == null || !externalBits.get(slot.index)) sharedSlots.remove(slot);
        }

        Boolean checkKnownAbsentFast(UUID id, long now) {
            if (!corrupt.isEmpty() || ownerCounts.containsKey(id)) return Boolean.FALSE;
            if (allRegionsLoaded) return Boolean.TRUE;
            if (retryFullScanAfterNanos != Long.MIN_VALUE && now - retryFullScanAfterNanos < 0) return Boolean.FALSE;
            return null;
        }

        boolean finishFullScan(UUID id, boolean complete) {
            if (complete) {
                allRegionsLoaded = true;
                retryFullScanAfterNanos = Long.MIN_VALUE;
            } else {
                retryFullScanAfterNanos = System.nanoTime() + 5_000_000_000L;
            }
            return complete && corrupt.isEmpty() && !ownerCounts.containsKey(id);
        }
    }

    private static final Set<Path> OPEN = ConcurrentHashMap.newKeySet();
    private final Path folder;
    private final FileChannel lock;
    private final ThreadLocal<Changes> collecting = new ThreadLocal<>();
    private final ThreadLocal<CompoundTag> ownedSnapshot = new ThreadLocal<>();
    private final Map<GlobalSavedSubLevelPointer, UUID> deletions = new HashMap<>();
    private final Object diskLock = new Object();
    // Writers force and close their channels before any reader can cache the new header.
    private final LinkedHashMap<Key, SectorFileStore> cache = new LinkedHashMap<>(16, .75f, true);
    private final Object stateLock = new Object();
    private final SlotCatalog catalog = new SlotCatalog();
    private final Map<Slot, Entry<Prepared>> stagedPayloads = new HashMap<>();
    private final Map<Long, Entry<int[]>> stagedHoldingIndices = new HashMap<>();
    private final Map<Long, int[]> durableIndices = new HashMap<>();
    private boolean needsRecovery;
    private long durableGeneration;
    private long generation;
    private Batch queued;
    private Batch active;
    private boolean closed;
    private ExecutorService executor;

    public SubLevelStorageEngine(Path folder) throws IOException {
        Files.createDirectories(folder);
        this.folder = folder.toRealPath();
        if (!OPEN.add(this.folder)) throw busy();
        try {
            lock = FileChannel.open(this.folder.resolve("storage.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                if (lock.tryLock() == null) throw busy();
                RollbackJournal.recoverIfNeeded(this.folder);
                try (var paths = Files.newDirectoryStream(this.folder, ".tx_deleted.*")) {
                    for (var path : paths) {
                        var name = path.getFileName().toString();
                        if (name.endsWith(".tmp")) continue;
                        String[] parts = name.split("\\.");
                        if (parts.length != 5) throw new IOException("Invalid deletion record " + path);
                        var local = SavedSubLevelPointer.unpack(Integer.parseInt(parts[4]));
                        deletions.put(new GlobalSavedSubLevelPointer(new ChunkPos(Long.parseLong(parts[3])),
                                local.storageIndex(), local.subLevelIndex()), UUID.fromString(parts[2]));
                    }
                }
                try {
                    drainDeletions();
                } catch (IOException ex) {
                    LogUtils.getLogger().error("Pending sub-level deletions in {}", folder, ex);
                }
            } catch (Throwable ex) {
                lock.close();
                throw ex;
            }
        } catch (Throwable ex) {
            OPEN.remove(this.folder);
            if (ex instanceof OverlappingFileLockException) throw busy();
            throw ex;
        }
    }

    private IllegalStateException busy() {
        return new IllegalStateException("Sub-level storage already open: " + folder);
    }

    private Path deletionFile(GlobalSavedSubLevelPointer pointer, UUID id) {
        return folder.resolve(".tx_deleted." + id + "." + pointer.chunkPos().toLong() + "." + pointer.local().packed());
    }

    <T> T withOwnedSnapshot(CompoundTag snapshot, Supplier<T> action) {
        ownedSnapshot.set(snapshot);
        try {
            return action.get();
        } finally {
            ownedSnapshot.remove();
        }
    }

    private boolean shouldCopy(CompoundTag tag) {
        if (tag == null || ownedSnapshot.get() != tag) return true;
        ownedSnapshot.remove();
        return false;
    }

    boolean ownsSlot(GlobalSavedSubLevelPointer pointer, UUID id) {
        var slot = new Slot(pointer.chunkPos(), pointer.local());
        if (!slot.valid()) return false;
        synchronized (stateLock) {
            if (closed || catalog.isUnwritable(slot) || deletions.containsValue(id)) return false;
            var staged = stagedPayloads.get(slot);
            if (staged != null && staged.value == null) return false;
            return id.equals(catalog.ownerOf(slot));
        }
    }

    boolean retiring(Set<UUID> ids) {
        synchronized (stateLock) {
            return deletions.values().stream().anyMatch(ids::contains);
        }
    }

    boolean reclaimed(GlobalSavedSubLevelPointer pointer) {
        var slot = new Slot(pointer.chunkPos(), pointer.local());
        synchronized (stateLock) {
            return catalog.isRegionLoaded(ChunkPos.asLong(slot.file.x(), slot.file.z()))
                    && !catalog.isOccupied(slot) && !stagedPayloads.containsKey(slot);
        }
    }

    /** A live object or a staged owner is not a checkpoint. Require the committed index and payload. */
    public boolean durable(UUID id, GlobalSavedSubLevelPointer pointer) {
        if (pointer == null) return false;
        var slot = new Slot(pointer.chunkPos(), pointer.local());
        synchronized (stateLock) {
            var index = durableIndices.get(pointer.chunkPos().toLong());
            return index != null && !closed && !deletions.containsValue(id)
                    && !catalog.isUnwritable(slot) && id.equals(catalog.ownerOf(slot))
                    && !stagedPayloads.containsKey(slot) && !stagedHoldingIndices.containsKey(pointer.chunkPos().toLong())
                    && Arrays.stream(index).anyMatch(word -> word == pointer.local().packed());
        }
    }

    /** For evicted members and restart only. Unknown/corrupt storage must never authorize cleanup. */
    public StorageReadStatus persisted(UUID id) {
        if (isKnownAbsent(id)) return StorageReadStatus.ABSENT;
        ChunkPos pos;
        try {
            pos = findIndexed(id);
        } catch (UncheckedIOException | NumberFormatException ex) {
            LogUtils.getLogger().error("Cannot verify persisted sub-level {}", id, ex);
            return StorageReadStatus.IO_ERROR;
        }
        if (pos == null) return StorageReadStatus.IO_ERROR;
        var chunk = read(pos).value();
        if (chunk == null) return StorageReadStatus.IO_ERROR;
        for (var local : chunk.getSubLevelPointers()) {
            var pointer = new GlobalSavedSubLevelPointer(pos, local.storageIndex(), local.subLevelIndex());
            if (!durable(id, pointer)) continue;
            var data = load(pos, local).value();
            if (data != null && id.equals(data.uuid())) return StorageReadStatus.PRESENT;
        }
        return StorageReadStatus.IO_ERROR;
    }

    synchronized void retire(UUID id, GlobalSavedSubLevelPointer pointer) {
        synchronized (stateLock) {
            if (closed) throw new IllegalStateException("Storage is closed");
            if (id.equals(deletions.get(pointer))) return;
        }
        try {
            RollbackJournal.replace(deletionFile(pointer, id), new byte[0]);
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
        synchronized (stateLock) {
            if (closed) throw new IllegalStateException("Storage is closed");
            deletions.put(pointer, id);
        }
    }

    // Scrub retired slots across all readable regions; retain durable tombstones until every region is inventoried.
    private synchronized void drainDeletions() throws IOException {
        if (deletions.isEmpty()) return;
        boolean allScanned = inventoryAllRegions();
        var retired = new HashSet<Slot>();
        for (var e : deletions.entrySet()) {
            var pointer = e.getKey();
            if (!inventory(pointer.chunkPos())) throw new IOException("Cannot drain deletion at " + pointer);
            var slot = new Slot(pointer.chunkPos(), pointer.local());
            synchronized (stateLock) {
                if (catalog.isUnwritable(slot)) throw new IOException("Unreadable retired slot " + pointer);
            }
        }
        boolean stagedAny = false;
        boolean hasCorrupt;
        synchronized (stateLock) {
            hasCorrupt = catalog.hasCorruptSlots();
            var deletedIds = new HashSet<>(deletions.values());
            catalog.collectRetiredSlots(deletedIds, deletions.keySet(), retired);
            var indices = new HashMap<>(durableIndices);
            stagedHoldingIndices.forEach((key, entry) -> indices.put(key, entry.value));
            for (var index : indices.entrySet()) {
                if (index.getValue() == null) continue;
                var pos = new ChunkPos(index.getKey());
                var kept = Arrays.stream(index.getValue())
                        .filter(p -> !retired.contains(new Slot(pos, SavedSubLevelPointer.unpack(p)))).toArray();
                if (kept.length != index.getValue().length) {
                    stagedHoldingIndices.put(index.getKey(), new Entry<>(++generation, kept.length == 0 ? null : kept));
                    stagedAny = true;
                }
            }
            for (var slot : retired) {
                if (catalog.isOccupied(slot) || stagedPayloads.containsKey(slot)) {
                    catalog.markOccupied(slot);
                    stagedPayloads.put(slot, new Entry<>(++generation, null));
                    stagedAny = true;
                }
            }
        }
        if (stagedAny) {
            await(submit());
        }
        if (!allScanned || hasCorrupt) {
            return;
        }
        for (var e : deletions.entrySet()) Files.deleteIfExists(deletionFile(e.getKey(), e.getValue()));
        RollbackJournal.syncDirectory(folder);
        synchronized (stateLock) { deletions.clear(); }
    }

    public void flush() throws IOException {
        drainDeletions();
        await(submit());
    }

    private static UUID owner(CompoundTag tag) {
        return tag != null && tag.hasUUID("uuid") ? tag.getUUID("uuid") : null;
    }

    private SectorFileStore open(Key key) throws IOException {
        recover();
        var file = cache.get(key);
        if (file != null || Files.notExists(key.path(folder))) return file;
        if (cache.size() >= 128) cache.pollFirstEntry().getValue().close();
        file = new SectorFileStore(folder, key, false);
        cache.put(key, file);
        return file;
    }

    private boolean inventory(ChunkPos pos) {
        long region = ChunkPos.asLong(pos.getRegionX(), pos.getRegionZ());
        synchronized (stateLock) {
            if (catalog.isRegionLoaded(region)) return true;
        }
        synchronized (diskLock) {
            synchronized (stateLock) {
                if (closed) return false;
                if (catalog.isRegionLoaded(region)) return true;
            }
            var key = new Key(pos, -1);
            var payloads = new HashMap<Slot, UUID>();
            var directSlots = new HashSet<Slot>();
            var damagedSlots = new HashSet<Slot>();
            var occupiedSlots = new HashSet<Slot>();
            var indices = new HashMap<Long, int[]>();
            var external = new HashSet<Slot>();
            try (var paths = Files.newDirectoryStream(folder, key.region() + ".*.slvls")) {
                for (var path : paths) {
                    String name = path.getFileName().toString();
                    var shard = new Key(pos, Integer.parseInt(name.substring(key.region().length() + 1, name.lastIndexOf('.'))));
                    var file = open(shard);
                    for (int i = 0; i < 1024; i++) if (file.span(i) != 0) {
                        var slot = new Slot(shard, i);
                        occupiedSlots.add(slot);
                        try {
                            var meta = file.inspect(i);
                            if (meta.external()) external.add(slot);
                            if (meta.owner() != null) payloads.put(slot, meta.owner());
                            else directSlots.add(slot);
                        } catch (IOException | RuntimeException ex) {
                            external.add(slot);
                            damagedSlots.add(slot);
                            LogUtils.getLogger().error("Unreadable payload {}/{}", shard, i, ex);
                        }
                    }
                }
                var file = open(key);
                if (file != null) for (int i = 0; i < 1024; i++) if (file.span(i) != 0) {
                    var chunk = new ChunkPos(key.x() * 32 + (i & 31), key.z() * 32 + (i >> 5));
                    if (file.external(i)) external.add(new Slot(key, i));
                    var tag = file.read(i);
                    if (!tag.contains("pointers", Tag.TAG_INT_ARRAY)) throw new IOException("Invalid holding index " + chunk);
                    var pointers = tag.getIntArray("pointers");
                    for (int packed : pointers) {
                        var slot = new Slot(chunk, SavedSubLevelPointer.unpack(packed));
                        if (!slot.valid()) throw new IOException("Invalid pointer in " + chunk);
                        occupiedSlots.add(slot);
                    }
                    indices.put(chunk.toLong(), pointers);
                }
            } catch (IOException | RuntimeException ex) {
                LogUtils.getLogger().error("Cannot inventory storage region {}", key, ex);
                return false;
            }
            synchronized (stateLock) {
                catalog.recordRegion(region, payloads, directSlots, damagedSlots, occupiedSlots, external);
                durableIndices.putAll(indices);
            }
            return true;
        }
    }

    private boolean inventoryAllRegions() {
        boolean complete = true;
        try (var paths = Files.newDirectoryStream(folder, "r.*.slvl?")) {
            for (var path : paths) {
                String[] parts = path.getFileName().toString().split("\\.");
                if (parts.length == 4 || parts.length == 5) {
                    try {
                        int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
                        if (!inventory(new ChunkPos(rx * 32, rz * 32))) complete = false;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            complete = false;
        }
        return complete;
    }

    public boolean isKnownAbsent(UUID id) {
        long now = System.nanoTime();
        synchronized (stateLock) {
            if (closed) return false;
            Boolean fast = catalog.checkKnownAbsentFast(id, now);
            if (fast != null) return fast;
        }
        boolean complete = inventoryAllRegions();
        synchronized (stateLock) {
            return !closed && catalog.finishFullScan(id, complete);
        }
    }

    public GlobalSavedSubLevelPointer allocate(ChunkPos pos, CompoundTag tag) {
        if (!inventory(pos)) return null;
        var prepared = Prepared.of(tag, shouldCopy(tag), 4096);
        UUID id = prepared == null ? null : owner(prepared.tag);
        if (id == null) return null;
        synchronized (stateLock) {
            if (closed || deletions.containsValue(id)) return null;
            var address = catalog.claimFreeSlot(pos, prepared.external);
            if (address == null) return null;
            var changes = collecting.get();
            if (prepared.external && catalog.addShared(address) && changes != null) changes.external.add(address);
            if (changes == null) {
                catalog.putOwner(address, id);
                stagedPayloads.put(address, new Entry<>(++generation, prepared));
            } else {
                changes.reserved.add(address);
                changes.payloads.put(address, prepared);
            }
            return new GlobalSavedSubLevelPointer(pos, (short) address.file.shard(), (short) address.index);
        }
    }

    ChunkPos findIndexed(UUID id) {
        try (var paths = Files.newDirectoryStream(folder, "r.*.slvlr")) {
            for (var path : paths) {
                var parts = path.getFileName().toString().split("\\.");
                inventory(new ChunkPos(Integer.parseInt(parts[1]) * 32, Integer.parseInt(parts[2]) * 32));
            }
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
        synchronized (stateLock) {
            for (var entry : durableIndices.entrySet()) {
                var pos = new ChunkPos(entry.getKey());
                for (int word : entry.getValue())
                    if (id.equals(catalog.ownerOf(new Slot(pos, SavedSubLevelPointer.unpack(word))))) return pos;
            }
        }
        return null;
    }

    boolean needsRelocation(GlobalSavedSubLevelPointer pointer, CompoundTag tag) {
        boolean conflict;
        synchronized (stateLock) {
            conflict = catalog.sharedConflict(new Slot(pointer.chunkPos(), pointer.local()));
        }
        return conflict && SectorFileStore.needsExternal(tag, 4096);
    }

    private static boolean hasPendingPayload(Changes changes, Slot slot) {
        for (var cur = changes; cur != null; cur = cur.parent) {
            if (cur.payloads.containsKey(slot)) return true;
            if (cur.retired.contains(slot)) return false;
        }
        return false;
    }

    private static boolean isPendingRetire(Changes changes, Slot slot, Entry<Prepared> staged) {
        for (var cur = changes; cur != null; cur = cur.parent) {
            if (cur.payloads.containsKey(slot)) return false;
            if (cur.retired.contains(slot)) return true;
        }
        return staged != null && staged.value == null;
    }

    private UUID effectiveOwner(Changes changes, Slot slot) {
        for (var cur = changes; cur != null; cur = cur.parent) {
            var prep = cur.payloads.get(slot);
            if (prep != null) return owner(prep.tag);
            if (cur.retired.contains(slot)) return null;
        }
        return catalog.ownerOf(slot);
    }

    public boolean stage(GlobalSavedSubLevelPointer pointer, CompoundTag tag) {
        var slot = new Slot(pointer.chunkPos(), pointer.local());
        if (!inventory(pointer.chunkPos()) || !slot.valid()) return false;
        var prepared = Prepared.of(tag, shouldCopy(tag), 4096);
        Changes changes = collecting.get();
        synchronized (stateLock) {
            if (closed || catalog.isUnwritable(slot)) return false;
            if (prepared == null) {
                if (changes != null) {
                    changes.payloads.remove(slot);
                    changes.retired.add(slot);
                    return true;
                }
                var retired = new HashSet<>(Set.of(slot));
                protectEffectiveReferences(retired, Map.of());
                if (retired.isEmpty()) return false;
            }
            var old = stagedPayloads.get(slot);
            if (prepared != null && isPendingRetire(changes, slot, old)) return false;
            if (prepared != null) {
                UUID existingOwner = effectiveOwner(changes, slot);
                if (catalog.isOccupied(slot) && existingOwner == null) return false;
                var id = owner(prepared.tag);
                if (id == null || deletions.containsValue(id) || existingOwner != null && !id.equals(existingOwner)) return false;
                if (prepared.external) {
                    if (catalog.sharedConflict(slot)) return false;
                    if (catalog.addShared(slot) && changes != null) changes.external.add(slot);
                }
                if (changes != null) {
                    if (!catalog.isOccupied(slot)) {
                        catalog.markOccupied(slot);
                        changes.reserved.add(slot);
                    }
                    changes.retired.remove(slot);
                    changes.payloads.put(slot, prepared);
                    return true;
                }
                catalog.putOwner(slot, id);
            } else {
                catalog.markOccupied(slot);
            }
            stagedPayloads.put(slot, new Entry<>(++generation, prepared));
            return true;
        }
    }

    public boolean stage(ChunkPos pos, SubLevelHoldingChunk chunk) {
        if (chunk instanceof HoldingChunkAccess access && !access.sablebettertps$hydrated() || !inventory(pos)) return false;
        int[] pointers = chunk == null ? null : packed(chunk);
        var changes = collecting.get();
        if (changes != null) {
            changes.indices.put(pos.toLong(), pointers);
            return true;
        }
        synchronized (stateLock) {
            if (!canIndex(pos, pointers)) return false;
            if (externalIndex(pointers)) catalog.addShared(indexSlot(pos));
            stagedHoldingIndices.put(pos.toLong(), new Entry<>(++generation, pointers));
            return true;
        }
    }

    private static Slot indexSlot(ChunkPos pos) {
        return new Slot(new Key(pos, -1), pos.getRegionLocalX() | pos.getRegionLocalZ() << 5);
    }

    private static CompoundTag indexTag(int[] pointers) {
        if (pointers == null) return null;
        var tag = new CompoundTag();
        tag.putIntArray("pointers", pointers);
        return tag;
    }

    private static boolean externalIndex(int[] pointers) {
        return pointers != null && pointers.length >= 2048 && SectorFileStore.needsExternal(indexTag(pointers), 128);
    }

    private boolean canIndex(ChunkPos pos, int[] pointers) {
        if (closed || externalIndex(pointers) && catalog.sharedConflict(indexSlot(pos))) return false;
        if (pointers != null) for (int p : pointers) {
            var slot = new Slot(pos, SavedSubLevelPointer.unpack(p));
            var entry = stagedPayloads.get(slot);
            var changes = collecting.get();
            boolean pending = hasPendingPayload(changes, slot);
            if (catalog.ownerOf(slot) == null && !pending) {
                var prior = durableIndices.get(pos.toLong());
                if (prior == null || Arrays.stream(prior).noneMatch(word -> word == p)) return false;
            }
            if (slot.index < 0 || !catalog.isOccupied(slot) || entry != null && entry.value == null && !pending) return false;
        }
        return true;
    }

    public boolean stageChanges(BooleanSupplier collect) {
        var parent = collecting.get();
        var changes = new Changes(parent, new HashMap<>(), new HashSet<>(), new HashMap<>(), new HashSet<>(), new HashSet<>());
        collecting.set(changes);
        boolean staged = false;
        try {
            if (!collect.getAsBoolean()) return false;
            synchronized (stateLock) {
                if (closed) return false;
                for (var index : changes.indices.entrySet())
                    if (!canIndex(new ChunkPos(index.getKey()), index.getValue())) return false;
                if (parent != null) {
                    parent.indices.putAll(changes.indices);
                    for (var slot : changes.retired) {
                        parent.payloads.remove(slot);
                        parent.retired.add(slot);
                    }
                    for (var e : changes.payloads.entrySet()) {
                        parent.retired.remove(e.getKey());
                        parent.payloads.put(e.getKey(), e.getValue());
                    }
                    parent.reserved.addAll(changes.reserved);
                    parent.external.addAll(changes.external);
                    staged = true;
                    return true;
                }
                protectEffectiveReferences(changes.retired, changes.indices);
                long gen = ++generation;
                changes.indices.forEach((k, v) -> {
                    if (externalIndex(v)) catalog.addShared(indexSlot(new ChunkPos(k)));
                    stagedHoldingIndices.put(k, new Entry<>(gen, v));
                });
                changes.payloads.forEach((k, v) -> {
                    catalog.putOwner(k, owner(v.tag));
                    stagedPayloads.put(k, new Entry<>(gen, v));
                });
                for (var slot : changes.retired) {
                    if (changes.reserved.contains(slot) && !catalog.hasOwner(slot) && !stagedPayloads.containsKey(slot)) {
                        if (changes.external.contains(slot)) catalog.removeShared(Set.of(slot));
                        catalog.unreserveIfUnowned(slot);
                    } else {
                        catalog.markOccupied(slot);
                        stagedPayloads.put(slot, new Entry<>(gen, null));
                    }
                }
                staged = true;
                return true;
            }
        } finally {
            if (parent == null) collecting.remove();
            else collecting.set(parent);
            if (!staged) synchronized (stateLock) {
                catalog.removeShared(changes.external);
                for (var slot : changes.reserved) {
                    if (!hasPendingPayload(parent, slot) && !stagedPayloads.containsKey(slot)) {
                        catalog.unreserveIfUnowned(slot);
                    }
                }
            }
        }
    }

    private static int[] packed(SubLevelHoldingChunk chunk) {
        return chunk.getSubLevelPointers().stream().mapToInt(SavedSubLevelPointer::packed).toArray();
    }

    private static SubLevelHoldingChunk chunk(ChunkPos pos, int[] image) {
        var chunk = new SubLevelHoldingChunk(pos);
        for (int p : image) chunk.getSubLevelPointers().add(SavedSubLevelPointer.unpack(p));
        return chunk;
    }

    public StorageReadResult<SubLevelHoldingChunk> read(ChunkPos pos) {
        if (!inventory(pos)) return StorageReadResult.error();
        synchronized (stateLock) {
            if (closed) return StorageReadResult.error();
            var entry = stagedHoldingIndices.get(pos.toLong());
            var image = entry == null ? durableIndices.get(pos.toLong()) : entry.value;
            if (image != null && !deletions.isEmpty())
                image = Arrays.stream(image).filter(p -> {
                    var local = SavedSubLevelPointer.unpack(p);
                    return !deletions.containsKey(new GlobalSavedSubLevelPointer(pos, local.storageIndex(), local.subLevelIndex()))
                            && !deletions.containsValue(catalog.ownerOf(new Slot(pos, local)));
                }).toArray();
            return image == null || image.length == 0 ? StorageReadResult.absent() : StorageReadResult.present(chunk(pos, image));
        }
    }

    private StorageReadResult<CompoundTag> payloadOverlay(Slot slot) {
        Entry<Prepared> entry;
        synchronized (stateLock) {
            if (closed) return StorageReadResult.error();
            UUID id = catalog.ownerOf(slot);
            if (id != null && deletions.containsValue(id)) return StorageReadResult.absent();
            entry = stagedPayloads.get(slot);
        }
        if (entry == null) return null;
        return entry.value == null ? StorageReadResult.absent() : StorageReadResult.present(entry.value.tag.copy());
    }

    private StorageReadResult<CompoundTag> read(ChunkPos pos, SavedSubLevelPointer pointer) throws IOException {
        var slot = new Slot(pos, pointer);
        if (!slot.valid()) return StorageReadResult.error();
        var hit = payloadOverlay(slot);
        if (hit != null) return hit;
        if (!inventory(pos)) return StorageReadResult.error();
        synchronized (diskLock) {
            hit = payloadOverlay(slot);
            if (hit != null) return hit;
            var file = open(slot.file);
            CompoundTag tag;
            try {
                tag = file == null ? null : file.read(slot.index);
            } catch (IOException | RuntimeException ex) {
                synchronized (stateLock) { catalog.markCorrupt(slot); }
                throw ex;
            }
            Entry<Prepared> overlay;
            synchronized (stateLock) {
                if (closed) return StorageReadResult.error();
                UUID known = catalog.ownerOf(slot);
                if (known != null && deletions.containsValue(known)) return StorageReadResult.absent();
                overlay = stagedPayloads.get(slot);
                if (overlay == null) {
                    if (tag == null) {
                        return known != null || catalog.isUnwritable(slot) ? StorageReadResult.error() : StorageReadResult.absent();
                    }
                    var id = owner(tag);
                    if (id == null) {
                        catalog.markUnowned(slot);
                        return StorageReadResult.error();
                    }
                    if (known == null && !catalog.isUnwritable(slot)) catalog.putOwner(slot, id);
                    return id.equals(catalog.ownerOf(slot)) ? StorageReadResult.present(tag) : StorageReadResult.error();
                }
            }
            return overlay.value == null ? StorageReadResult.absent() : StorageReadResult.present(overlay.value.tag.copy());
        }
    }

    public StorageReadResult<SubLevelData> load(ChunkPos pos, SavedSubLevelPointer pointer) {
        try {
            var read = read(pos, pointer);
            if (read.value() == null) return new StorageReadResult<>(read.status(), null);
            var data = SubLevelSerializer.fromData(read.value());
            var bounds = data.bounds();
            if (bounds.minX == 0 && bounds.minY == 0 && bounds.minZ == 0 &&
                    bounds.maxX == 0 && bounds.maxY == 0 && bounds.maxZ == 0) {
                var p = data.pose().position();
                bounds.set(p.x, p.y, p.z, p.x, p.y, p.z).expand(1.0);
            }
            data.setOriginLoadedChunk(pos);
            return StorageReadResult.present(data);
        } catch (IOException | RuntimeException ex) {
            LogUtils.getLogger().error("Cannot read sub-level {} at {}", pointer, pos, ex);
            return StorageReadResult.error();
        }
    }

    public CompletableFuture<Void> submit() {
        synchronized (stateLock) {
            if (closed) throw new IllegalStateException("Storage is closed");
            if (queued != null && queued.gen == generation) return queued.done;
            if (active != null && active.gen == generation && !active.done.isCompletedExceptionally()) return active.done;
            if (active == null && stagedPayloads.isEmpty() && stagedHoldingIndices.isEmpty()) return CompletableFuture.completedFuture(null);
            var done = queued == null ? new CompletableFuture<Void>() : queued.done;
            queued = new Batch(generation, Map.copyOf(stagedPayloads), Map.copyOf(stagedHoldingIndices), done);
            if (active == null) {
                active = queued;
                queued = null;
                try {
                    if (executor == null) executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true)
                            .name("sablebettertps-storage-io-", 0).factory());
                    executor.execute(this::drain);
                } catch (RuntimeException | Error ex) {
                    active = null;
                    done.completeExceptionally(ex);
                    throw ex;
                }
            }
            return done;
        }
    }

    private void drain() {
        while (true) {
            Batch batch;
            synchronized (stateLock) { batch = active; }
            try {
                synchronized (diskLock) { commit(batch); }
                batch.done.complete(null);
            } catch (Throwable ex) {
                LogUtils.getLogger().error("Cannot commit sub-level generation {}", batch.gen, ex);
                batch.done.completeExceptionally(ex);
            }
            synchronized (stateLock) {
                active = queued;
                queued = null;
                if (active == null) return;
            }
        }
    }

    public static void await(CompletableFuture<Void> done) throws IOException {
        try {
            done.join();
        } catch (CompletionException ex) {
            throw new IOException("Sub-level commit failed", ex.getCause());
        }
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        try (Closeable unlock = () -> { try { lock.close(); } finally { OPEN.remove(folder); } };
             Closeable release = () -> {
                 try {
                     if (executor != null) executor.close();
                 } finally {
                     synchronized (diskLock) { closeCache(); }
                 }
             }) {
            IOException drainFailure = null;
            try {
                drainDeletions();
            } catch (IOException ex) {
                drainFailure = ex;
            }
            CompletableFuture<Void> done;
            synchronized (stateLock) {
                try {
                    done = submit();
                } finally {
                    closed = true;
                }
            }
            try {
                await(done);
            } catch (IOException ex) {
                if (drainFailure != null) drainFailure.addSuppressed(ex);
                else drainFailure = ex;
            }
            if (drainFailure != null) throw drainFailure;
        }
    }

    private void closeCache() throws IOException {
        IOException failure = null;
        while (!cache.isEmpty()) {
            try { cache.pollFirstEntry().getValue().close(); }
            catch (IOException ex) {
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            }
        }
        if (failure != null) throw failure;
    }

    private void recover() throws IOException {
        if (needsRecovery) {
            closeCache();
            RollbackJournal.recoverIfNeeded(folder);
            needsRecovery = false;
        }
    }

    public void pruneCache() throws IOException {
        synchronized (diskLock) {
            recover();
            for (var it = cache.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                if (entry.getValue().empty()) {
                    entry.getValue().close();
                    it.remove();
                    if (SableServerConfig.SUB_LEVEL_STORAGE_PRUNING.get()) Files.deleteIfExists(entry.getKey().path(folder));
                }
            }
        }
    }

    private void commit(Batch batch) throws IOException {
        var writes = new LinkedHashMap<Key, Map<Integer, SectorFileStore.Payload>>();
        var captured = new LinkedHashMap<Key, Map<Integer, CompoundTag>>();
        batch.payloads.forEach((slot, e) -> {
            if (e.gen <= durableGeneration) return;
            if (e.value == null && Files.notExists(slot.file.path(folder))
                    && Files.notExists(slot.file.legacy(folder, slot.index))
                    && Files.notExists(slot.file.side(folder, slot.index))) return;
            writes.computeIfAbsent(slot.file, k -> new LinkedHashMap<>()).put(slot.index, e.value == null ? null : e.value.payload());
            captured.computeIfAbsent(slot.file, k -> new LinkedHashMap<>()).put(slot.index, e.value == null ? null : e.value.tag);
        });
        batch.indices.forEach((chunk, e) -> {
            if (e.gen <= durableGeneration) return;
            var pos = new ChunkPos(chunk);
            var slot = indexSlot(pos);
            var tag = indexTag(e.value);
            writes.computeIfAbsent(slot.file, k -> new LinkedHashMap<>()).put(slot.index, tag == null ? null : new SectorFileStore.Payload(tag, null));
            captured.computeIfAbsent(slot.file, k -> new LinkedHashMap<>()).put(slot.index, tag);
        });
        for (var key : writes.keySet()) {
            var file = cache.remove(key);
            if (file != null) file.close();
        }
        recover();
        var images = new ArrayList<RollbackJournal.Image>();
        for (var e : captured.entrySet()) images.add(RollbackJournal.capture(folder, e.getKey(), e.getValue()));
        needsRecovery = true;
        RollbackJournal.begin(folder, images);
        var external = new HashMap<Key, BitSet>();
        for (var e : writes.entrySet()) {
            var key = e.getKey();
            if (key.shard() >= 0) e.getValue().values().removeIf(Objects::isNull);
            if (e.getValue().isEmpty()) continue;
            try (var file = new SectorFileStore(folder, key, true)) {
                external.put(key, file.write(e.getValue(), true));
            }
        }
        RollbackJournal.syncDirectory(folder);
        RollbackJournal.reclaim(folder, RollbackJournal.commit(folder, images));
        needsRecovery = false;
        synchronized (stateLock) {
            batch.indices.forEach((chunk, e) -> {
                if (e.value == null) durableIndices.remove(chunk);
                else durableIndices.put(chunk, e.value);
                if (stagedHoldingIndices.remove(chunk, e)) {
                    var slot = indexSlot(new ChunkPos(chunk));
                    catalog.syncSharedAfterCommit(slot, external.get(slot.file));
                }
            });
            batch.payloads.forEach((slot, e) -> {
                if (stagedPayloads.remove(slot, e)) {
                    catalog.syncSharedAfterCommit(slot, external.get(slot.file));
                    if (e.value == null) catalog.releaseSlot(slot);
                }
            });
            durableGeneration = batch.gen;
        }
        for (var image : images) {
            if (image.pages().stream().noneMatch(p -> p.retire() || image.key().shard() < 0)) continue;
            var path = image.key().path(folder);
            if (Files.notExists(path)) continue;
            boolean empty;
            try (var file = new SectorFileStore(folder, image.key(), false)) {
                empty = file.empty();
            }
            if (empty && SableServerConfig.SUB_LEVEL_STORAGE_PRUNING.get()) Files.deleteIfExists(path);
        }
    }

    private void protectEffectiveReferences(Set<Slot> retired, Map<Long, int[]> next) {
        if (retired.isEmpty()) return;
        durableIndices.forEach((key, image) -> {
            if (!next.containsKey(key) && !stagedHoldingIndices.containsKey(key)) excludeReferences(retired, key, image);
        });
        stagedHoldingIndices.forEach((key, entry) -> {
            if (!next.containsKey(key)) excludeReferences(retired, key, entry.value);
        });
        next.forEach((key, image) -> excludeReferences(retired, key, image));
    }

    private static void excludeReferences(Set<Slot> retired, long key, int[] pointers) {
        if (pointers == null) return;
        var pos = new ChunkPos(key);
        for (int p : pointers) retired.remove(new Slot(pos, SavedSubLevelPointer.unpack(p)));
    }
}

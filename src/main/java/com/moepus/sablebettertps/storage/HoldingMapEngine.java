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

import com.moepus.sablebettertps.config.ConfigManager;
import com.moepus.sablebettertps.storage.SubLevelFootprintTicketTracker.Footprint;
import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.api.SubLevelHelper;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.mixinterface.toast.SableToastableServer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.storage.*;
import dev.ryanhcode.sable.sublevel.storage.holding.*;
import dev.ryanhcode.sable.sublevel.storage.serialization.*;
import dev.ryanhcode.sable.sublevel.tracking_points.*;
import it.unimi.dsi.fastutil.longs.*;
import it.unimi.dsi.fastutil.objects.*;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.Visibility;

public final class HoldingMapEngine {
    private static final class LoadRetries {
        private record Retry(int attempts, long afterTick) {}

        private final LongSet indexUnreadable = new LongOpenHashSet();
        private final LongSet incompletePayloads = new LongOpenHashSet();
        private final Long2ObjectOpenHashMap<Retry> scheduled = new Long2ObjectOpenHashMap<>();

        void scheduleImmediate(long key) {
            scheduled.put(key, new Retry(0, Long.MIN_VALUE));
        }

        void cancel(long key) {
            scheduled.remove(key);
        }

        boolean isHydrated(long key) {
            return !indexUnreadable.contains(key) && !incompletePayloads.contains(key);
        }

        boolean isIndexReadable(long key) {
            return !indexUnreadable.contains(key);
        }

        void markIndexError(long key) {
            indexUnreadable.add(key);
        }

        void clearErrors(long key) {
            indexUnreadable.remove(key);
            incompletePayloads.remove(key);
        }

        void markIncompletePayload(long key) {
            incompletePayloads.add(key);
            scheduled.putIfAbsent(key, new Retry(0, Long.MIN_VALUE));
        }

        void markShellFallback(long key) {
            indexUnreadable.add(key);
            scheduled.putIfAbsent(key, new Retry(0, Long.MIN_VALUE));
        }

        boolean hasScheduled() {
            return !scheduled.isEmpty();
        }

        LongArrayList dueChunks(long now) {
            var due = new LongArrayList();
            for (var it = scheduled.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                if (now >= e.getValue().afterTick) due.add(e.getLongKey());
            }
            return due;
        }

        void finishAttempt(long key, long now) {
            if (isHydrated(key)) {
                scheduled.remove(key);
                return;
            }
            var prev = scheduled.get(key);
            int attempts = (prev == null ? 0 : prev.attempts) + 1;
            long delay = attempts <= 1 ? 0L : Math.min(1200L, 20L << Math.min(attempts - 2, 6));
            scheduled.put(key, new Retry(attempts, now + delay));
        }
    }

    private record Stamp(byte[] digest) {
        static Stamp of(CompoundTag tag) {
            try {
                var md = MessageDigest.getInstance("SHA-256");
                try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), md))) {
                    tag.write(out);
                }
                return new Stamp(md.digest());
            } catch (IOException | NoSuchAlgorithmException ex) {
                throw new AssertionError(ex);
            }
        }
        @Override public boolean equals(Object o) { return o instanceof Stamp s && Arrays.equals(digest, s.digest); }
        @Override public int hashCode() { return Arrays.hashCode(digest); }
    }

    private record Publication(
            UUID id,
            GlobalSavedSubLevelPointer last,
            GlobalSavedSubLevelPointer next,
            HoldingSubLevel stagedHeld,
            Stamp stagedStamp) {}

    private final ServerLevel level;
    private final ServerSubLevelContainer container;
    private final SubLevelStorage storage;
    private final Object2ObjectMap<UUID, HoldingSubLevel> allHoldingSubLevels;
    private final Long2ObjectMap<SubLevelHoldingChunk> loadedHoldingChunks;
    private final LongSet dirtyHoldingChunks;
    private final ObjectSet<ChunkPos> queuedUnloads;
    private final ObjectSet<GlobalSavedSubLevelPointer> queuedDeletion;

    private final ObjectSet<GlobalSavedSubLevelPointer> pendingSlotReclaims = new ObjectOpenHashSet<>();
    private final LoadRetries retries = new LoadRetries();
    private final SubLevelFootprintTicketTracker tickets = new SubLevelFootprintTicketTracker();
    private final ConcurrentChunkStatusQueue status = new ConcurrentChunkStatusQueue();
    private final Set<HoldingSubLevel> quarantined = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<HoldingSubLevel, Stamp> cleanStamps = Collections.synchronizedMap(new IdentityHashMap<>());
    private final List<Publication> publications = new ArrayList<>();
    private final HoldingPromoter promoter;
    private long lastTicketRefreshTick = Long.MIN_VALUE;

    public HoldingMapEngine(ServerLevel level,
                            ServerSubLevelContainer container,
                            SubLevelStorage storage,
                            Object2ObjectMap<UUID, HoldingSubLevel> allHoldingSubLevels,
                            Long2ObjectMap<SubLevelHoldingChunk> loadedHoldingChunks,
                            LongSet dirtyHoldingChunks,
                            ObjectSet<ChunkPos> queuedUnloads,
                            ObjectSet<GlobalSavedSubLevelPointer> queuedDeletion) {
        this.level = level;
        this.container = container;
        this.storage = storage;
        this.allHoldingSubLevels = allHoldingSubLevels;
        this.loadedHoldingChunks = loadedHoldingChunks;
        this.dirtyHoldingChunks = dirtyHoldingChunks;
        this.queuedUnloads = queuedUnloads;
        this.queuedDeletion = queuedDeletion;
        this.promoter = new HoldingPromoter(level, container, this);
    }

    private CheckedSubLevelStorage disk() { return (CheckedSubLevelStorage) storage; }

    int cleanStampCount() { return cleanStamps.size(); }

    boolean isQuarantined(HoldingSubLevel held) { return quarantined.contains(held); }

    HoldingSubLevel findHolding(UUID id) { return allHoldingSubLevels.get(id); }

    boolean isKnownAbsent(UUID id) { return disk().sablebettertps$coordinator().isKnownAbsent(id); }

    void refreshGroupTickets(UUID owner, List<Footprint> footprints, int cap) {
        tickets.refreshGroup(level, owner, footprints, cap);
    }

    boolean hasActiveFootprintTickets(UUID owner) {
        return tickets.hasActive(owner);
    }

    boolean isHeldFootprintTicket(UUID owner, long chunkKey) {
        return tickets.isHeldBy(owner, chunkKey);
    }

    void warnAndReleaseFootprintTickets(UUID owner, int minUncovered, int memberCount, int cap) {
        tickets.warnAndRelease(level, owner, minUncovered, memberCount, cap);
    }

    void applyFootprintTargets(UUID owner, LongOpenHashSet targets) {
        tickets.applyTargets(level, owner, targets);
    }

    void restoreQuarantined(ChunkPos pos, HoldingSubLevel member) {
        var chunk = loadedHoldingChunks.get(pos.toLong());
        if (chunk == null) chunk = getOrLoadHoldingChunk(pos, true);
        chunk.acceptHoldingSubLevel(member);
        quarantined.add(member);
    }

    void withdrawPromoted(Object2ObjectMap<UUID, HoldingSubLevel> source, UUID id, HoldingSubLevel held) {
        if (allHoldingSubLevels.remove(id, held)) dropEntryMeta(held);
        if (source.get(id) != null) source.remove(id);
        else removeFromChunks(id);
    }

    private void dropEntryMeta(HoldingSubLevel held) {
        if (held != null) {
            quarantined.remove(held);
            cleanStamps.remove(held);
        }
    }

    public void updateChunkStatus(ChunkPos pos, boolean loaded) {
        status.update(pos.toLong(), loaded);
    }

    public void processUnloads() {
        var changes = status.drain();
        int unloadIndex = 0;
        int loadIndex = 0;
        try {
            if (changes.toUnload().length != 0) {
                var forced = container.collectForceLoadedSubLevels();
                for (; unloadIndex < changes.toUnload().length; unloadIndex++) {
                    long key = changes.toUnload()[unloadIndex];
                    retries.cancel(key);
                    processUnload(new ChunkPos(key), forced);
                }
            }
            for (; loadIndex < changes.toLoad().length; loadIndex++) {
                retries.scheduleImmediate(changes.toLoad()[loadIndex]);
            }
        } finally {
            for (int i = unloadIndex; i < changes.toUnload().length; i++) {
                status.restoreIfAbsent(changes.toUnload()[i], false);
            }
            for (int i = loadIndex; i < changes.toLoad().length; i++) {
                status.restoreIfAbsent(changes.toLoad()[i], true);
            }
        }
        if (retries.hasScheduled()) {
            long now = level.getGameTime();
            var due = retries.dueChunks(now);
            for (int i = 0; i < due.size(); i++) processLoad(new ChunkPos(due.getLong(i)), now);
        }
    }

    private void processLoad(ChunkPos pos, long now) {
        long key = pos.toLong();
        queuedUnloads.remove(pos);
        var chunk = getOrLoadHoldingChunk(pos, false);
        retries.finishAttempt(key, now);
        if (chunk != null) chunk.markKeepLoaded();
    }

    public void processChanges() {
        reconcileEntries();
        processUnloads();
        if (!allHoldingSubLevels.isEmpty()) {
            promoter.beginPass();
            try {
                var visited = new HashSet<UUID>();
                for (var chunk : List.copyOf(loadedHoldingChunks.values())) {
                    if (queuedUnloads.contains(chunk.getChunkPos())) continue;
                    var entries = ((HoldingChunkAccess) chunk).sablebettertps$entries();
                    if (entries.isEmpty()) continue;
                    visited.clear();
                    for (var held : List.copyOf(entries.values())) {
                        var id = held.data().uuid();
                        if (!visited.contains(id) && !promoter.isSettledUnready(id) && entries.get(id) == held) {
                            promoter.promote(promoter.takeGroup(entries, held, false, visited));
                        }
                    }
                }
            } finally {
                promoter.endPass();
            }
        }
        refreshLiveTickets();
    }

    public void loadHoldingSubLevel(HoldingSubLevel held) {
        promoter.promote(List.of(held));
    }

    public void snatchAndLoad(GlobalSavedSubLevelPointer pointer, UUID id) {
        getOrLoadHoldingChunk(pointer.chunkPos(), false);
        var held = allHoldingSubLevels.get(id);
        if (held == null) {
            var pos = disk().sablebettertps$coordinator().findIndexed(id);
            if (pos != null) getOrLoadHoldingChunk(pos, false);
            held = allHoldingSubLevels.get(id);
        }
        if (held == null) return;
        var chunk = loadedHoldingChunks.get(held.data().getOriginLoadedChunk().toLong());
        promoter.promote(promoter.takeGroup(((HoldingChunkAccess) chunk).sablebettertps$entries(), held, true, new HashSet<>()));
    }

    public void register(ChunkPos pos, HoldingSubLevel held) {
        promoter.invalidatePass();
        var id = held.data().uuid();
        var previous = allHoldingSubLevels.put(id, held);
        if (previous != null && previous != held) {
            dropEntryMeta(previous);
            var origin = previous.data().getOriginLoadedChunk();
            if (origin != null && !origin.equals(pos)) {
                var oldChunk = loadedHoldingChunks.get(origin.toLong());
                if (oldChunk != null) ((HoldingChunkAccess) oldChunk).sablebettertps$entries().remove(id, previous);
            }
        }
    }

    private void reconcileEntries() {
        if (!allHoldingSubLevels.isEmpty()) {
            allHoldingSubLevels.values().removeIf(held -> {
                var pos = held.data().getOriginLoadedChunk();
                var chunk = pos == null ? null : loadedHoldingChunks.get(pos.toLong());
                if (chunk == null || ((HoldingChunkAccess) chunk).sablebettertps$entries().get(held.data().uuid()) != held) {
                    dropEntryMeta(held);
                    return true;
                }
                return false;
            });
        }
        for (var chunk : loadedHoldingChunks.values()) {
            var entries = ((HoldingChunkAccess) chunk).sablebettertps$entries();
            if (!entries.isEmpty()) entries.values().removeIf(held -> {
                if (allHoldingSubLevels.get(held.data().uuid()) != held) {
                    dropEntryMeta(held);
                    return true;
                }
                return false;
            });
        }
        if (!cleanStamps.isEmpty()) cleanStamps.keySet().removeIf(held -> allHoldingSubLevels.get(held.data().uuid()) != held);
        if (!quarantined.isEmpty()) quarantined.removeIf(held -> allHoldingSubLevels.get(held.data().uuid()) != held);
    }

    public SubLevelHoldingChunk getOrLoadHoldingChunk(ChunkPos pos, boolean create) {
        var chunk = lookup(pos).value();
        if (chunk == null && create) {
            chunk = loadedHoldingChunks.get(pos.toLong());
            return chunk != null ? chunk : newChunk(pos);
        }
        return chunk;
    }

    private SubLevelHoldingChunk newChunk(ChunkPos pos) {
        var chunk = new SubLevelHoldingChunk(pos);
        ((HoldingChunkAccess) chunk).sablebettertps$attach(this);
        ((HoldingChunkAccess) chunk).sablebettertps$setHydrated(retries.isIndexReadable(pos.toLong()));
        loadedHoldingChunks.put(pos.toLong(), chunk);
        return chunk;
    }

    private StorageReadResult<SubLevelHoldingChunk> lookup(ChunkPos pos) {
        long key = pos.toLong();
        var cached = loadedHoldingChunks.get(key);
        if (cached != null && retries.isHydrated(key)) return StorageReadResult.present(cached);
        var result = disk().sablebettertps$loadHoldingChunkChecked(pos);
        if (result.status() == StorageReadStatus.IO_ERROR) {
            retries.markIndexError(key);
            if (cached != null) ((HoldingChunkAccess) cached).sablebettertps$setHydrated(false);
            return result;
        }
        retries.clearErrors(key);
        if (result.value() == null) {
            if (cached != null) ((HoldingChunkAccess) cached).sablebettertps$setHydrated(true);
            return cached == null ? result : StorageReadResult.present(cached);
        }
        var chunk = cached == null ? result.value() : cached;
        if (cached != null) {
            for (var local : result.value().getSubLevelPointers()) addPointer(chunk, local);
        }
        ((HoldingChunkAccess) chunk).sablebettertps$attach(this);
        ((HoldingChunkAccess) chunk).sablebettertps$setHydrated(true);
        loadedHoldingChunks.put(key, chunk);
        for (var it = chunk.getSubLevelPointers().iterator(); it.hasNext();) {
            var local = it.next();
            var pointer = new GlobalSavedSubLevelPointer(pos, local.storageIndex(), local.subLevelIndex());
            if (queuedDeletion.contains(pointer) || pendingSlotReclaims.contains(pointer)) continue;
            var read = disk().sablebettertps$loadSubLevelChecked(pos, local);
            if (read.status() == StorageReadStatus.ABSENT) {
                it.remove();
                dirtyHoldingChunks.add(key);
                queuedDeletion.add(pointer);
                continue;
            }
            if (read.status() == StorageReadStatus.IO_ERROR) {
                retries.markIncompletePayload(key);
                continue;
            }
            var data = read.value();
            if (data == null) continue;
            var live = (ServerSubLevel) container.getSubLevel(data.uuid());
            var held = allHoldingSubLevels.get(data.uuid());
            if (live != null || held != null) {
                var current = live != null ? live.getLastSerializationPointer() : held.pointer();
                if (current != null && !pointer.equals(current)) {
                    it.remove();
                    dirtyHoldingChunks.add(key);
                    queuedDeletion.add(pointer);
                }
            } else {
                var entry = new HoldingSubLevel(data, pointer);
                cleanStamps.put(entry, Stamp.of(data.fullTag()));
                chunk.acceptHoldingSubLevel(entry);
            }
        }
        return StorageReadResult.present(chunk);
    }

    private static void addPointer(SubLevelHoldingChunk chunk, SavedSubLevelPointer local) {
        if (!chunk.getSubLevelPointers().contains(local)) chunk.getSubLevelPointers().add(local);
    }

    void forget(UUID id) {
        dropEntryMeta(allHoldingSubLevels.remove(id));
        removeFromChunks(id);
    }

    private void removeFromChunks(UUID id) {
        for (var chunk : loadedHoldingChunks.values()) ((HoldingChunkAccess) chunk).sablebettertps$entries().remove(id);
    }

    public void queueDeletion(ServerSubLevel sub) {
        var pointer = sub.getLastSerializationPointer();
        if (pointer != null) retire(sub.getUniqueId(), pointer);
        for (var move : publications) if (move.id.equals(sub.getUniqueId())) retire(move.id, move.next);
        forget(sub.getUniqueId());
        tickets.expire(level, sub.getUniqueId(), false);
    }

    /** Startup compensation must not depend on loading a complete dependency chain. */
    public void purgeForRecovery(UUID id) throws IOException {
        var live = (ServerSubLevel) container.getSubLevel(id);
        if (live != null) container.removeSubLevel(live, SubLevelRemovalReason.REMOVED);
        if (container.getSubLevel(id) != null) throw new IOException("Still live during recovery: " + id);
        for (var move : publications) if (move.id.equals(id)) retire(id, move.next);
        var held = allHoldingSubLevels.get(id);
        if (held != null && held.pointer() != null) retire(id, held.pointer());
        forget(id);
        var coordinator = disk().sablebettertps$coordinator();
        if (coordinator.retiring(Set.of(id)) || coordinator.isKnownAbsent(id)) return;
        var pos = coordinator.findIndexed(id);
        if (pos == null) throw new IOException("Unknown recovery location for " + id);
        var index = disk().sablebettertps$loadHoldingChunkChecked(pos).value();
        if (index == null) throw new IOException("Missing recovery index for " + id);
        for (var local : index.getSubLevelPointers()) {
            var pointer = new GlobalSavedSubLevelPointer(pos, local.storageIndex(), local.subLevelIndex());
            if (!coordinator.durable(id, pointer)) continue;
            retire(id, pointer);
            return;
        }
        throw new IOException("Cannot verify recovery slot for " + id);
    }

    /** Finish the previous incarnation before reusing its UUID, not just its physical slot. */
    public boolean prepareRestore(Set<UUID> ids) {
        var coordinator = disk().sablebettertps$coordinator();
        if (publications.stream().anyMatch(move -> ids.contains(move.id)) && !finishPublications()) return false;
        if (coordinator.retiring(ids) && (!disk().sablebettertps$flushChecked() || coordinator.retiring(ids))) {
            return false;
        }
        // A direct storage flush also drains deletions. Never let a leftover reclaim erase a
        // subsequent allocation of the same physical slot in this region.
        queuedDeletion.removeIf(coordinator::reclaimed);
        pendingSlotReclaims.removeIf(coordinator::reclaimed);
        return true;
    }

    void retire(UUID id, GlobalSavedSubLevelPointer pointer) {
        disk().sablebettertps$coordinator().retire(id, pointer);
        dirtyHoldingChunks.add(pointer.chunkPos().toLong());
        queuedDeletion.add(pointer);
        var chunk = lookup(pointer.chunkPos()).value();
        if (chunk != null) chunk.getSubLevelPointers().removeIf(pointer.local()::equals);
    }

    private boolean removed(ServerSubLevel sub) {
        if (!sub.isRemoved()) return false;
        if (container.getSubLevel(sub.getUniqueId()) == sub) container.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
        else queueDeletion(sub);
        return true;
    }

    private List<ServerSubLevel> chain(ServerSubLevel root) {
        if (removed(root) || container.getSubLevel(root.getUniqueId()) != root) return List.of();
        var chain = new ArrayList<>(SubLevelHelper.getLoadingDependencyChain(root));
        chain.removeIf(this::removed);
        return chain;
    }

    private SubLevelData data(ServerSubLevel sub, List<UUID> ids) {
        if (removed(sub)) return null;
        var data = SubLevelCodec.snapshot(sub, ids);
        if (data == null) {
            if (sub.getLastSerializationPointer() == null) container.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
            else Sable.LOGGER.warn("Keeping saved slot {} for uninitialized sub-level {}", sub.getLastSerializationPointer(), sub.getUniqueId());
        }
        return data;
    }

    public void moveToUnloaded(ServerSubLevel root, ChunkPos pos) {
        moveToUnloaded(root, pos, container.collectForceLoadedSubLevels());
    }

    private void moveToUnloaded(ServerSubLevel root, ChunkPos pos, Collection<ServerSubLevel> forced) {
        var chain = chain(root);
        if (chain.stream().anyMatch(sub -> forced.contains(sub)
                || dev.ryanhcode.sable.SableConfig.SUB_LEVELS_WITH_PLAYERS_CANNOT_UNLOAD.getAsBoolean()
                && !level.getPlayers(player -> {
                    var center = player.getBoundingBox().getCenter();
                    return sub.boundingBox().contains(center.x, center.y, center.z);
                }).isEmpty())) return;
        var ids = chain.stream().map(SubLevel::getUniqueId).toList();
        for (var sub : chain) {
            var data = data(sub, ids);
            if (data != null) {
                var chunk = getOrLoadHoldingChunk(pos, true);
                var held = new HoldingSubLevel(data, sub.getLastSerializationPointer());
                chunk.acceptHoldingSubLevel(held);
                dirtyHoldingChunks.add(pos.toLong());
            }
            if (container.getSubLevel(sub.getUniqueId()) == sub) {
                container.removeSubLevel(sub, SubLevelRemovalReason.UNLOADED);
                if (data == null && sub.getLastSerializationPointer() != null) {
                    retries.markShellFallback(sub.getLastSerializationPointer().chunkPos().toLong());
                }
            }
        }
    }

    public void processUnload(ChunkPos pos, Collection<ServerSubLevel> forced) {
        if (!loadedHoldingChunks.containsKey(pos.toLong())) return;
        queuedUnloads.add(pos);
        double x = pos.getMinBlockX(), z = pos.getMinBlockZ();
        var roots = new ObjectArrayList<ServerSubLevel>();
        for (var sub : container.queryIntersecting(new BoundingBox3d(x, -Double.MAX_VALUE, z, x + 16, Double.MAX_VALUE, z + 16))) {
            roots.add((ServerSubLevel) sub);
        }
        for (var sub : roots) {
            // Unloading an earlier root can detach the rest of its dependency chain.
            if (container.getSubLevel(sub.getUniqueId()) == sub && (!forced.contains(sub) || sub.isRemoved())) {
                moveToUnloaded(sub, pos, forced);
            }
        }
    }

    private boolean write(
            SubLevelData data,
            GlobalSavedSubLevelPointer last,
            ChunkPos pos,
            boolean ownedSnapshot,
            HoldingSubLevel stagedHeld,
            Stamp stagedStamp,
            Map<HoldingSubLevel, Stamp> stamped) {
        try {
            var target = lookup(pos);
            if (target.status() == StorageReadStatus.IO_ERROR ||
                    last != null && !last.chunkPos().equals(pos) && lookup(last.chunkPos()).status() == StorageReadStatus.IO_ERROR)
                return failed(data, last);
            var chunk = target.value() == null ? newChunk(pos) : target.value();
            var coordinator = disk().sablebettertps$coordinator();
            if (last != null && last.chunkPos().equals(pos) && !coordinator.needsRelocation(last, data.fullTag())) {
                boolean ok = ownedSnapshot
                        ? coordinator.withOwnedSnapshot(data.fullTag(), () -> disk().sablebettertps$saveSubLevelAtPointerChecked(last, data))
                        : disk().sablebettertps$saveSubLevelAtPointerChecked(last, data);
                if (!ok) return failed(data, last);
                addPointer(chunk, last.local());
                if (stagedHeld != null && stagedStamp != null && stamped != null) {
                    stamped.put(stagedHeld, stagedStamp);
                }
            } else {
                var next = ownedSnapshot
                        ? coordinator.withOwnedSnapshot(data.fullTag(), () -> storage.attemptSaveSubLevel(pos, data))
                        : storage.attemptSaveSubLevel(pos, data);
                if (next == null) return failed(data, last);
                publications.add(new Publication(data.uuid(), last, next, stagedHeld, stagedStamp));
                if (last != null) dirtyHoldingChunks.add(last.chunkPos().toLong());
            }
            dirtyHoldingChunks.add(pos.toLong());
            return true;
        } catch (RuntimeException ex) {
            Sable.LOGGER.error("Failed staging sub-level {} at {}", data.uuid(), pos, ex);
            return failed(data, last);
        }
    }

    private boolean failed(SubLevelData data, GlobalSavedSubLevelPointer last) {
        Sable.LOGGER.error("Failed saving sub-level {}, retaining {}", data.uuid(), last);
        if (level.getServer() instanceof SableToastableServer toastable) toastable.sable$reportSubLevelSaveFailure(data);
        return false;
    }

    private boolean finishPublications() {
        if (publications.isEmpty()) return true;
        if (!disk().sablebettertps$flushChecked()) {
            Sable.LOGGER.error("Cannot commit sub-level migration");
            return false;
        }
        publishPointers();
        return true;
    }

    private void publishPointers() {
        var points = SubLevelTrackingPointSavedData.getOrLoad(level);
        for (var move : publications) {
            var live = (ServerSubLevel) container.getSubLevel(move.id);
            var held = allHoldingSubLevels.get(move.id);
            if (live == null && held == null && queuedDeletion.contains(move.next)) continue;
            if (live != null) live.setLastSerializationPointer(move.next);
            if (held != null) {
                held.setPointer(move.next);
                if (held == move.stagedHeld && move.stagedStamp != null) {
                    cleanStamps.put(held, move.stagedStamp);
                } else {
                    cleanStamps.remove(held);
                }
            }
            if (move.last != null) {
                var old = loadedHoldingChunks.get(move.last.chunkPos().toLong());
                if (old != null) old.getSubLevelPointers().removeIf(move.last.local()::equals);
            }
            addPointer(loadedHoldingChunks.get(move.next.chunkPos().toLong()), move.next.local());
            for (var entry : points.getAllTrackingPoints()) {
                var point = entry.getValue();
                if (point.inSubLevel() && move.id.equals(point.subLevelID()))
                    points.setTrackingPoint(entry.getKey(), new TrackingPoint(true, move.id, move.next, point.point(), null));
            }
        }
        publications.clear();
    }

    /** The migration caller owns these fresh instances until this generation is acknowledged. */
    public void checkpointRestored(List<ServerSubLevel> members) throws IOException {
        if (members.isEmpty() || !finishPublications()) throw new IOException("Cannot begin group checkpoint");
        var coordinator = disk().sablebettertps$coordinator();
        boolean staged = false;
        try {
            staged = coordinator.stageChanges(() -> stageRestored(members)
                    && persistIndices(new LongOpenHashSet(), true));
        } finally {
            if (!staged) publications.clear();
        }
        if (!staged) throw new IOException("Cannot stage restored group");
        // Submit to the existing writer, without draining unrelated deletions. On failure keep
        // publications: queueDeletion must retire even reserved slots without a published pointer.
        SubLevelStorageEngine.await(coordinator.submit());
        publishPointers();
        for (var sub : members) {
            var id = sub.getUniqueId();
            if (sub.isRemoved() || container.getSubLevel(id) != sub
                    || !coordinator.durable(id, sub.getLastSerializationPointer())) {
                throw new IOException("Unconfirmed destination member " + id);
            }
        }
    }

    private boolean stageRestored(List<ServerSubLevel> members) {
        var remaining = new HashSet<>(members);
        for (var root : members) {
            if (!remaining.contains(root)) continue;
            var chain = SubLevelHelper.getLoadingDependencyChain(root);
            var ids = chain.stream().map(SubLevel::getUniqueId).toList();
            var p = root.logicalPose().position();
            var pos = new ChunkPos(BlockPos.containing(p.x, p.y, p.z));
            for (var sub : chain) {
                if (!remaining.remove(sub)) continue;
                if (sub.getLastSerializationPointer() != null || container.getSubLevel(sub.getUniqueId()) != sub)
                    return false;
                var data = SubLevelCodec.snapshot(sub, ids);
                if (data == null || !write(data, null, pos, true, null, null, null)) return false;
            }
        }
        return remaining.isEmpty() && publications.size() == members.size();
    }

    public void saveAll() {
        try {
            reconcileEntries();
            if (!finishPublications()) return;
            var retained = new LongOpenHashSet();
            var stamped = new IdentityHashMap<HoldingSubLevel, Stamp>();
            save(() -> stageShips(retained, stamped), retained, stamped);
            SubLevelTicketsSavedData.getOrLoad(level).setDirty();
        } catch (RuntimeException ex) {
            Sable.LOGGER.error("Failed saving sub-levels", ex);
        }
    }

    private boolean stageShips(LongSet retainedChunks, Map<HoldingSubLevel, Stamp> stamped) {
        var visited = new HashSet<ServerSubLevel>();
        for (var root : List.copyOf(container.getAllSubLevels())) {
            if (visited.contains(root)) continue;
            var chain = chain(root);
            if (chain.isEmpty()) continue;
            var p = root.logicalPose().position();
            var pos = new ChunkPos(BlockPos.containing(p.x, p.y, p.z));
            var ids = chain.stream().map(SubLevel::getUniqueId).toList();
            for (var sub : chain) {
                if (!visited.add(sub)) continue;
                var last = sub.getLastSerializationPointer();
                SubLevelData data;
                try {
                    data = data(sub, ids);
                } catch (RuntimeException ex) {
                    Sable.LOGGER.error("Failed serializing sub-level {}", sub.getUniqueId(), ex);
                    retainedChunks.add(pos.toLong());
                    if (last != null) retainedChunks.add(last.chunkPos().toLong());
                    continue;
                }
                if (data != null && !write(data, last, pos, true, null, null, null)) {
                    retainedChunks.add(pos.toLong());
                    if (last != null) retainedChunks.add(last.chunkPos().toLong());
                }
                var chunk = loadedHoldingChunks.get(pos.toLong());
                if (chunk != null) chunk.markKeepLoaded();
            }
        }
        var coordinator = disk().sablebettertps$coordinator();
        for (var chunk : new ObjectArrayList<>(loadedHoldingChunks.values())) {
            var pos = chunk.getChunkPos();
            boolean chunkFailed = false;
            for (var held : new ObjectArrayList<>(chunk.getLoadedHoldingSubLevels().iterator())) {
                var stamp = Stamp.of(held.data().fullTag());
                if (held.pointer() != null && held.pointer().chunkPos().equals(pos)) {
                    var clean = cleanStamps.get(held);
                    if (clean != null && clean.equals(stamp) && coordinator.ownsSlot(held.pointer(), held.data().uuid())) {
                        addPointer(chunk, held.pointer().local());
                        continue;
                    }
                    if (quarantined.contains(held)) {
                        var prior = disk().sablebettertps$loadSubLevelChecked(pos, held.pointer().local());
                        if (prior.status() == StorageReadStatus.IO_ERROR) {
                            chunkFailed = true;
                            retainedChunks.add(pos.toLong());
                            continue;
                        }
                        if (prior.value() != null && prior.value().fullTag().equals(held.data().fullTag())) {
                            stamped.put(held, stamp);
                            continue;
                        }
                    }
                }
                if (!write(held.data(), held.pointer(), pos, false, held, stamp, stamped)) {
                    chunkFailed = true;
                    retainedChunks.add(pos.toLong());
                    if (held.pointer() != null) retainedChunks.add(held.pointer().chunkPos().toLong());
                }
            }
            if (!chunkFailed && !retainedChunks.contains(pos.toLong())
                    && (chunk.isEmpty() || !chunk.shouldKeepLoaded() && hidden(pos))) {
                queuedUnloads.add(pos);
            } else {
                queuedUnloads.remove(pos);
            }
        }
        for (var pos : queuedUnloads) dirtyHoldingChunks.add(pos.toLong());
        return true;
    }

    private boolean hidden(ChunkPos pos) {
        var holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(pos.toLong());
        return holder == null || Visibility.fromFullChunkStatus(holder.getFullStatus()) == Visibility.HIDDEN;
    }

    private boolean persistIndices(LongSet failedDirty, boolean movesOnly) {
        var disk = disk();
        var requiredByMove = new LongOpenHashSet();
        for (var move : publications) {
            if (move.last != null) requiredByMove.add(move.last.chunkPos().toLong());
            requiredByMove.add(move.next.chunkPos().toLong());
        }
        for (long key : (movesOnly ? requiredByMove : dirtyHoldingChunks).toLongArray()) {
            var pos = new ChunkPos(key);
            var chunk = lookup(pos);
            if (chunk.status() == StorageReadStatus.IO_ERROR) {
                failedDirty.add(key);
                if (requiredByMove.contains(key)) return false;
                continue;
            }
            var value = chunk.value();
            var index = new SubLevelHoldingChunk(pos);
            if (value != null) index.getSubLevelPointers().addAll(value.getSubLevelPointers());
            for (var move : publications) {
                if (move.last != null && move.last.chunkPos().equals(pos)) index.getSubLevelPointers().removeIf(move.last.local()::equals);
                if (move.next.chunkPos().equals(pos)) addPointer(index, move.next.local());
            }
            if (!disk.sablebettertps$stageHoldingChunk(pos, index.getSubLevelPointers().isEmpty() ? null : index)) {
                failedDirty.add(key);
                if (requiredByMove.contains(key)) return false;
            }
        }
        return true;
    }

    private void save(BooleanSupplier stage, LongSet retainedChunks, Map<HoldingSubLevel, Stamp> stamped) {
        var coordinator = disk().sablebettertps$coordinator();
        var failedDirty = new LongOpenHashSet();
        var reclaimed = new ObjectOpenHashSet<GlobalSavedSubLevelPointer>();
        var failedReclaims = new ObjectOpenHashSet<GlobalSavedSubLevelPointer>();
        boolean staged = false;
        try {
            staged = coordinator.stageChanges(() -> {
                if (!stage.getAsBoolean() || !reclaim(retainedChunks, reclaimed, failedReclaims) || !persistIndices(failedDirty, false)) return false;
                for (var move : publications)
                    if (move.last != null && !disk().sablebettertps$saveSubLevelAtPointerChecked(move.last, null)) return false;
                return true;
            });
        } catch (RuntimeException ex) {
            Sable.LOGGER.error("Failed staging sub-level storage changes", ex);
        } finally {
            if (!staged) {
                publications.clear();
                queuedDeletion.addAll(reclaimed);
                pendingSlotReclaims.removeAll(reclaimed);
            }
        }
        if (!staged) {
            Sable.LOGGER.error("Cannot stage sub-level storage changes");
            return;
        }
        if (!publications.isEmpty()) {
            if (!finishPublications()) return;
        } else if (AsyncSaveScope.isAsync() && pendingSlotReclaims.size() == failedReclaims.size()) {
            coordinator.submit();
        } else if (!disk().sablebettertps$flushChecked()) {
            return;
        }
        cleanStamps.putAll(stamped);
        dirtyHoldingChunks.clear();
        dirtyHoldingChunks.addAll(failedDirty);
        pendingSlotReclaims.clear();
        pendingSlotReclaims.addAll(failedReclaims);
        quarantined.clear();
        retainedChunks.addAll(failedDirty);
        for (var it = queuedUnloads.iterator(); it.hasNext();) {
            var pos = it.next();
            if (retainedChunks.contains(pos.toLong())) continue;
            var chunk = loadedHoldingChunks.remove(pos.toLong());
            if (chunk != null) for (var held : chunk.getLoadedHoldingSubLevels()) {
                if (allHoldingSubLevels.remove(held.data().uuid(), held)) dropEntryMeta(held);
            }
            it.remove();
        }
    }

    private boolean reclaim(LongSet retainedChunks, Set<GlobalSavedSubLevelPointer> reclaimed,
                            Set<GlobalSavedSubLevelPointer> failedReclaims) {
        if (queuedDeletion.isEmpty() && pendingSlotReclaims.isEmpty()) return true;
        var references = new HashSet<GlobalSavedSubLevelPointer>();
        for (var sub : container.getAllSubLevels()) references.add(sub.getLastSerializationPointer());
        for (var held : allHoldingSubLevels.values()) references.add(held.pointer());
        for (var p : new ObjectArrayList<>(queuedDeletion)) {
            if (references.contains(p)) continue;
            var result = lookup(p.chunkPos());
            if (result.status() == StorageReadStatus.IO_ERROR) {
                retainedChunks.add(p.chunkPos().toLong());
                continue;
            }
            if (result.value() != null && result.value().getSubLevelPointers().removeIf(p.local()::equals)) dirtyHoldingChunks.add(p.chunkPos().toLong());
            queuedDeletion.remove(p);
            pendingSlotReclaims.add(p);
            reclaimed.add(p);
        }
        for (var chunk : loadedHoldingChunks.values()) {
            for (var local : chunk.getSubLevelPointers()) {
                references.add(new GlobalSavedSubLevelPointer(chunk.getChunkPos(), local.storageIndex(), local.subLevelIndex()));
            }
        }
        var slots = new HashSet<GlobalSavedSubLevelPointer>();
        for (var pointer : references) if (pointer != null) slots.add(slot(pointer));
        var disk = disk();
        for (var pointer : new ObjectArrayList<>(pendingSlotReclaims)) {
            if (!slots.contains(slot(pointer)) &&
                    !disk.sablebettertps$saveSubLevelAtPointerChecked(pointer, null)) {
                Sable.LOGGER.error("Cannot reclaim sub-level slot {}", pointer);
                failedReclaims.add(pointer);
            }
        }
        return true;
    }

    private static GlobalSavedSubLevelPointer slot(GlobalSavedSubLevelPointer pointer) {
        var pos = pointer.chunkPos();
        return new GlobalSavedSubLevelPointer(new ChunkPos(pos.getRegionX(), pos.getRegionZ()), pointer.storageIndex(), pointer.subLevelIndex());
    }

    public void collectReady(Object2ObjectMap<UUID, HoldingSubLevel> entries, Set<UUID> visited,
                             Object2ObjectMap<UUID, HoldingSubLevel> ready) {
        promoter.collectReady(entries, visited, ready);
    }

    public Collection<HoldingSubLevel> takeGroup(Object2ObjectMap<UUID, HoldingSubLevel> source, HoldingSubLevel root,
                                                 boolean force, Set<UUID> visited) {
        return promoter.takeGroup(source, root, force, visited);
    }

    private void refreshLiveTickets() {
        long now = level.getGameTime();
        if (lastTicketRefreshTick != Long.MIN_VALUE && now >= lastTicketRefreshTick && now - lastTicketRefreshTick < 5) return;
        lastTicketRefreshTick = now;
        int cap = ConfigManager.get().dependencyTicketCap();
        var ships = container.getAllSubLevels();
        if (cap > 0 && !ships.isEmpty() && !level.players().isEmpty()) {
            var forced = container.collectForceLoadedSubLevels();
            for (var sub : ships) {
                if (!sub.isRemoved() && !forced.contains(sub)) {
                    tickets.refresh(level, sub.getUniqueId(), Footprint.of(sub.boundingBox()), cap);
                }
            }
        }
        tickets.expire(level, null, false);
    }

    public void close() {
        try {
            try (storage) {
                tickets.expire(level, null, true);
                try {
                    if (finishPublications() && (!queuedDeletion.isEmpty() || !pendingSlotReclaims.isEmpty())) {
                        save(() -> true, new LongOpenHashSet(), Map.of());
                    }
                } catch (RuntimeException ex) {
                    Sable.LOGGER.error("Failed saving pending sub-level deletions during close", ex);
                }
            }
        } catch (Exception ex) {
            Sable.LOGGER.error("Failed closing sub-level storage", ex);
        }
    }
}

package com.moepus.sablebettertps.storage;

import dev.ryanhcode.sable.sublevel.storage.HoldingSubLevel;
import dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunk;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelStorage;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HoldingDependencyAndTicketTrackerTest {
    @Test void collectsSurvivorsAcrossHoldingChunks(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "groups", dir);
    }

    static void groups(Path dir) throws Exception {
        try (var storage = new SubLevelStorage(dir)) {
            var f = new HoldingFixture(dir, storage);
            var first = f.chunk(new ChunkPos(0, 0), true);
            var second = f.chunk(new ChunkPos(1, 0), true);
            var a = UUID.randomUUID();
            var b = UUID.randomUUID();
            var root = new HoldingSubLevel(HoldingFixture.data(a, List.of(b, UUID.randomUUID())), null);
            var dep = new HoldingSubLevel(HoldingFixture.data(b, List.of(a)), null);
            first.acceptHoldingSubLevel(root);
            second.acceptHoldingSubLevel(dep);
            assertSame(root, f.map.getHoldingSubLevel(a));
            assertSame(dep, f.map.getHoldingSubLevel(b));
            var ready = new Object2ObjectOpenHashMap<UUID, HoldingSubLevel>();
            first.collectReadySubLevels(f.level, ready);
            assertEquals(Map.of(a, root, b, dep), ready);
            assertNull(f.map.getHoldingSubLevel(a));
            assertNull(f.map.getHoldingSubLevel(b));
            assertEquals(List.of(b), root.data().dependencies());
            assertFalse(first.getLoadedHoldingSubLevels().iterator().hasNext());
            assertFalse(second.getLoadedHoldingSubLevels().iterator().hasNext());

            first.acceptHoldingSubLevel(root);
            second.acceptHoldingSubLevel(dep);
            var snatch = SubLevelHoldingChunk.class.getDeclaredMethod("snatch", UUID.class);
            snatch.setAccessible(true);
            assertEquals(List.of(root, dep), List.copyOf((Collection<?>) snatch.invoke(first, a)));
            assertFalse(second.getLoadedHoldingSubLevels().iterator().hasNext());

            var setDirty = dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunkMap.class
                    .getDeclaredMethod("setDirty", ChunkPos.class);
            setDirty.setAccessible(true);
            assertEquals(void.class, setDirty.getReturnType());
            setDirty.invoke(f.map, new ChunkPos(1, 0));
            var allField = dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunkMap.class
                    .getDeclaredField("allHoldingSubLevels");
            var localField = SubLevelHoldingChunk.class.getDeclaredField("loadedHoldingSubLevels");
            assertEquals(it.unimi.dsi.fastutil.objects.Object2ObjectMap.class, allField.getType());
            assertEquals(it.unimi.dsi.fastutil.objects.Object2ObjectMap.class, localField.getType());
            localField.setAccessible(true);
            second.acceptHoldingSubLevel(dep);
            assertSame(dep, ((Map<?, ?>) localField.get(second)).remove(b));
            assertFalse(second.getLoadedHoldingSubLevels().iterator().hasNext());
        }
    }

    @Test void waitsForDependencyInAnotherHoldingIndex(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "unloadedDependency", dir);
    }

    static void unloadedDependency(Path dir) throws Exception {
        var a = new ChunkPos(0, 0);
        var b = new ChunkPos(32, 0);
        var dependency = HoldingFixture.data(UUID.randomUUID(), List.of());
        var stale = UUID.randomUUID();
        var root = new HoldingSubLevel(HoldingFixture.data(UUID.randomUUID(), List.of(dependency.uuid(), stale)), null);
        try (var storage = new SubLevelStorage(dir)) {
            var pointer = storage.attemptSaveSubLevel(b, dependency);
            var chunk = new SubLevelHoldingChunk(b);
            chunk.getSubLevelPointers().add(pointer.local());
            storage.attemptSaveHoldingChunk(b, chunk);
            storage.flush();
        }
        try (var storage = new SubLevelStorage(dir)) {
            var f = new HoldingFixture(dir, storage);
            var first = f.chunk(a, true);
            first.acceptHoldingSubLevel(root);
            var ready = new Object2ObjectOpenHashMap<UUID, HoldingSubLevel>();
            first.collectReadySubLevels(f.level, ready);
            assertTrue(ready.isEmpty());
            assertEquals(List.of(dependency.uuid()), root.data().dependencies());
            f.chunk(b, false);
            first.collectReadySubLevels(f.level, ready);
            assertEquals(Set.of(root.data().uuid(), dependency.uuid()), ready.keySet());
        }

        // 32-ship unready cycle across 32 holding chunks memoizes within a tick while unidirectional ready child still promotes
        var cycleDir = dir.resolve("cycle-memo");
        java.nio.file.Files.createDirectories(cycleDir);
        try (var storage = new SubLevelStorage(cycleDir)) {
            var f = new HoldingFixture(cycleDir, storage);
            var dmReads = new java.util.concurrent.atomic.AtomicInteger();
            f.level.cache.distanceManager = new DistanceManager(Runnable::run, Runnable::run) {
                @Override protected boolean isChunkToRemove(long pos) { return false; }
                @Override protected ChunkHolder getChunk(long pos) { return null; }
                @Override protected ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder holder, int old) { return holder; }
                @Override public boolean inBlockTickingRange(long key) {
                    dmReads.incrementAndGet();
                    int x = ChunkPos.getX(key);
                    return (x >= -32 && x <= -2) || x <= -200;
                }
            };
            final class CycleChunkMap extends ChunkMap {
                DistanceManager dm;
                private CycleChunkMap() { super(null, null, null, null, null, null, null, null, null, null, null, 0, false); }
                @Override public DistanceManager getDistanceManager() { return dm; }
            }
            var cm = HoldingFixture.bare(CycleChunkMap.class);
            cm.dm = f.level.cache.distanceManager;
            HoldingFixture.set(ServerChunkCache.class, f.level.cache, "chunkMap", cm);
            var server = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedServer.class);
            var plist = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedPlayerList.class);
            HoldingFixture.set(net.minecraft.server.players.PlayerList.class, plist, "simulationDistance", 8);
            server.setPlayerList(plist);
            f.level.server = server;
            f.level.players = List.of();
            final class StubPlot extends dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot {
                private StubPlot() { super(null, 0, 0, 0, null); }
                @Override public void load(net.minecraft.nbt.CompoundTag tag) {}
                @Override public void onRemove() {}
            }
            final class StubShip extends dev.ryanhcode.sable.sublevel.ServerSubLevel {
                private StubShip() { super(null, 0, 0, null); }
                @Override public void deleteAllEntities() {}
                @Override public void onRemove() {}
            }
            var stubContainer = new dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer(f.level, 2, 7, 0, 0) {
                @Override protected dev.ryanhcode.sable.sublevel.SubLevel createSubLevel(
                        int x, int z, dev.ryanhcode.sable.companion.math.Pose3d pose, UUID id) {
                    var sub = HoldingFixture.bare(StubShip.class);
                    var plot = HoldingFixture.bare(StubPlot.class);
                    try {
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.plot.LevelPlot.class, plot, "plotPos", new ChunkPos(x, z));
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.plot.LevelPlot.class, plot, "loadedChunks", List.of());
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "plot", plot);
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "level", f.level);
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "pose", pose);
                    } catch (Exception ex) { throw new AssertionError(ex); }
                    sub.setUniqueId(id);
                    return sub;
                }
            };
            f.level.container = stubContainer;
            HoldingFixture.set(dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunkMap.class, f.map, "container", stubContainer);
            HoldingFixture.set(dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer.class, stubContainer, "holdingChunkMap", f.map);
            var hmEngine = ((HoldingGroupAccess) f.map).sablebettertps$engine();
            HoldingFixture.set(HoldingMapEngine.class, hmEngine, "container", stubContainer);
            var promField = HoldingMapEngine.class.getDeclaredField("promoter");
            promField.setAccessible(true);
            HoldingFixture.set(HoldingPromoter.class, promField.get(hmEngine), "container", stubContainer);

            int n = 32;
            var ids = new ArrayList<UUID>(n);
            for (int i = 0; i < n; i++) ids.add(UUID.randomUUID());
            for (int i = 0; i < n; i++) {
                int cx = -(i + 2);
                var pos = new ChunkPos(cx, -2);
                var c = f.chunk(pos, true);
                c.markKeepLoaded();
                var d = HoldingFixture.data(ids.get(i), List.of(ids.get((i + 1) % n)));
                d.bounds().set(cx * 16.0 + 4.0, 0, -28.0, cx * 16.0 + 8.0, 4.0, -24.0);
                c.acceptHoldingSubLevel(new HoldingSubLevel(d, null));
            }
            dmReads.set(0);
            hmEngine.processChanges();
            assertTrue(dmReads.get() >= 1 && dmReads.get() <= 32,
                    "32-ship cycle with 1 unready member must evaluate closure once (<= 32 reads), got " + dmReads.get());

            // Add unidirectional unreadyParent (at x=-50, unloaded) -> readyChild (at x=-205, loaded)
            UUID unreadyParentId = UUID.randomUUID();
            UUID readyChildId = UUID.randomUUID();
            var parentChunk = f.chunk(new ChunkPos(-50, -2), true);
            parentChunk.markKeepLoaded();
            var childChunk = f.chunk(new ChunkPos(-205, -2), true);
            childChunk.markKeepLoaded();
            var parentData = HoldingFixture.data(unreadyParentId, List.of(readyChildId));
            parentData.bounds().set(-50 * 16.0 + 4.0, 0, -28.0, -50 * 16.0 + 8.0, 4.0, -24.0);
            var childData = HoldingFixture.data(readyChildId, List.of());
            childData.bounds().set(-205 * 16.0 + 4.0, 0, -28.0, -205 * 16.0 + 8.0, 4.0, -24.0);
            parentChunk.acceptHoldingSubLevel(new HoldingSubLevel(parentData, null));
            childChunk.acceptHoldingSubLevel(new HoldingSubLevel(childData, null));

            dmReads.set(0);
            hmEngine.processChanges();
            assertTrue(dmReads.get() <= 66,
                    "Unready cycle must remain memoized alongside unidirectional promotion, got " + dmReads.get());
            assertNotNull(f.map.getHoldingSubLevel(unreadyParentId), "Unready unidirectional parent must remain in holding");
            assertNull(f.map.getHoldingSubLevel(readyChildId),
                    "Unidirectional ready dependency must not be suppressed by unready parent's visit");
        }

        // 32-ship unidirectional chain (only tail unready) runs in O(N) instead of 528 visits,
        // promotes ready sub-chains, and refreshes each unready sub-group's own ticket budget independently.
        var chainDir = dir.resolve("chain-memo");
        java.nio.file.Files.createDirectories(chainDir);
        try (var storage = new SubLevelStorage(chainDir)) {
            var f = new HoldingFixture(chainDir, storage);
            var chainReads = new java.util.concurrent.atomic.AtomicInteger();
            f.level.cache.distanceManager = new DistanceManager(Runnable::run, Runnable::run) {
                @Override protected boolean isChunkToRemove(long pos) { return false; }
                @Override protected ChunkHolder getChunk(long pos) { return null; }
                @Override protected ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder holder, int old) { return holder; }
                @Override public boolean inBlockTickingRange(long key) {
                    chainReads.incrementAndGet();
                    int x = ChunkPos.getX(key);
                    return (x >= -131 && x <= -101) || (x >= -210 && x <= -205);
                }
            };
            final class ChainChunkMap extends ChunkMap {
                DistanceManager dm;
                private ChainChunkMap() { super(null, null, null, null, null, null, null, null, null, null, null, 0, false); }
                @Override public DistanceManager getDistanceManager() { return dm; }
            }
            var cm = HoldingFixture.bare(ChainChunkMap.class);
            cm.dm = f.level.cache.distanceManager;
            HoldingFixture.set(ServerChunkCache.class, f.level.cache, "chunkMap", cm);
            var server = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedServer.class);
            var plist = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedPlayerList.class);
            HoldingFixture.set(net.minecraft.server.players.PlayerList.class, plist, "simulationDistance", 8);
            server.setPlayerList(plist);
            f.level.server = server;
            var nearPlayer = HoldingFixture.bare(Player.class);
            nearPlayer.pos = new ChunkPos(-401, -2);
            f.level.players = List.of(nearPlayer);

            final class ChainPlot extends dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot {
                private ChainPlot() { super(null, 0, 0, 0, null); }
                @Override public void load(net.minecraft.nbt.CompoundTag tag) {}
                @Override public void onRemove() {}
            }
            final class ChainShip extends dev.ryanhcode.sable.sublevel.ServerSubLevel {
                private ChainShip() { super(null, 0, 0, null); }
                @Override public void deleteAllEntities() {}
                @Override public void onRemove() {}
            }
            var stubContainer = new dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer(f.level, 2, 7, 0, 0) {
                @Override protected dev.ryanhcode.sable.sublevel.SubLevel createSubLevel(
                        int x, int z, dev.ryanhcode.sable.companion.math.Pose3d pose, UUID id) {
                    var sub = HoldingFixture.bare(ChainShip.class);
                    var plot = HoldingFixture.bare(ChainPlot.class);
                    try {
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.plot.LevelPlot.class, plot, "plotPos", new ChunkPos(x, z));
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.plot.LevelPlot.class, plot, "loadedChunks", List.of());
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "plot", plot);
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "level", f.level);
                        HoldingFixture.set(dev.ryanhcode.sable.sublevel.SubLevel.class, sub, "pose", pose);
                    } catch (Exception ex) { throw new AssertionError(ex); }
                    sub.setUniqueId(id);
                    return sub;
                }
            };
            f.level.container = stubContainer;
            HoldingFixture.set(dev.ryanhcode.sable.sublevel.storage.holding.SubLevelHoldingChunkMap.class, f.map, "container", stubContainer);
            HoldingFixture.set(dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer.class, stubContainer, "holdingChunkMap", f.map);
            var hmEngine = ((HoldingGroupAccess) f.map).sablebettertps$engine();
            HoldingFixture.set(HoldingMapEngine.class, hmEngine, "container", stubContainer);
            var promField = HoldingMapEngine.class.getDeclaredField("promoter");
            promField.setAccessible(true);
            HoldingFixture.set(HoldingPromoter.class, promField.get(hmEngine), "container", stubContainer);

            int chainLen = 32;
            var chainIds = new ArrayList<UUID>(chainLen);
            for (int i = 0; i < chainLen; i++) {
                chainIds.add(UUID.fromString(String.format("10000000-0000-4000-8000-%012x", i + 1)));
            }
            for (int i = 0; i < chainLen; i++) {
                int cx = -(101 + i); // -101..-131 loaded, -132 unloaded!
                var c = f.chunk(new ChunkPos(cx, -2), true);
                c.markKeepLoaded();
                List<UUID> deps = i + 1 < chainLen ? List.of(chainIds.get(i + 1)) : List.of();
                var d = HoldingFixture.data(chainIds.get(i), deps);
                d.bounds().set(cx * 16.0 + 4.0, 0, -28.0, cx * 16.0 + 8.0, 4.0, -24.0);
                c.acceptHoldingSubLevel(new HoldingSubLevel(d, null));
            }
            chainReads.set(0);
            hmEngine.processChanges();
            assertEquals(32, chainReads.get(),
                    "32-ship unidirectional chain must evaluate each column once instead of 528 re-walks");

            // Ready sub-chain (R1 -> R2 at -205, -206) under unready ancestor U (-300) promotes,
            // AND oversized unready parent P (-350..-320 = 31 chunks > default cap? use explicit cap) -> small child C (-400, nearPlayer) refreshes C's ticket!
            var cfgField = com.moepus.sablebettertps.config.ConfigManager.class.getDeclaredField("active");
            cfgField.setAccessible(true);
            var prevCfg = cfgField.get(null);
            cfgField.set(null, new com.moepus.sablebettertps.config.SableBetterTpsConfig(true, true, true, true, true, 12));
            try {
                UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID(), uRoot = UUID.randomUUID();
                var cR2 = f.chunk(new ChunkPos(-206, -2), true); cR2.markKeepLoaded();
                var dR2 = HoldingFixture.data(r2, List.of());
                dR2.bounds().set(-206 * 16.0 + 4.0, 0, -28.0, -206 * 16.0 + 8.0, 4.0, -24.0);
                cR2.acceptHoldingSubLevel(new HoldingSubLevel(dR2, null));

                var cR1 = f.chunk(new ChunkPos(-205, -2), true); cR1.markKeepLoaded();
                var dR1 = HoldingFixture.data(r1, List.of(r2));
                dR1.bounds().set(-205 * 16.0 + 4.0, 0, -28.0, -205 * 16.0 + 8.0, 4.0, -24.0);
                cR1.acceptHoldingSubLevel(new HoldingSubLevel(dR1, null));

                var cU = f.chunk(new ChunkPos(-300, -2), true); cU.markKeepLoaded();
                var dU = HoldingFixture.data(uRoot, List.of(r1));
                dU.bounds().set(-300 * 16.0 + 4.0, 0, -28.0, -300 * 16.0 + 8.0, 4.0, -24.0);
                cU.acceptHoldingSubLevel(new HoldingSubLevel(dU, null));

                UUID bigParent = UUID.fromString("f0000000-0000-4000-8000-000000000001");
                UUID smallChild = UUID.fromString("e0000000-0000-4000-8000-000000000001");
                var cBig = f.chunk(new ChunkPos(-350, -2), true); cBig.markKeepLoaded();
                var dBig = HoldingFixture.data(bigParent, List.of(smallChild));
                // 20 chunks wide (-350..-331), exceeds cap=12
                dBig.bounds().set(-350 * 16.0 + 4.0, 0, -28.0, -331 * 16.0 + 8.0, 4.0, -24.0);
                cBig.acceptHoldingSubLevel(new HoldingSubLevel(dBig, null));

                var cSmall = f.chunk(new ChunkPos(-400, -2), true); cSmall.markKeepLoaded();
                var dSmall = HoldingFixture.data(smallChild, List.of());
                dSmall.bounds().set(-400 * 16.0 + 4.0, 0, -28.0, -400 * 16.0 + 8.0, 4.0, -24.0);
                cSmall.acceptHoldingSubLevel(new HoldingSubLevel(dSmall, null));

                f.level.cache.tickets.clear();
                hmEngine.processChanges();
                assertNotNull(f.map.getHoldingSubLevel(uRoot));
                assertNull(f.map.getHoldingSubLevel(r1), "Ready sub-chain head R1 must promote");
                assertNull(f.map.getHoldingSubLevel(r2), "Ready sub-chain tail R2 must promote");

                // Even if bigParent ran after smallChild (sharing minKey=smallChild), calling collectReady/processChanges when smallChild has distinct minKey (`bigParent < smallChild`) keeps smallChild's ticket!
                UUID bigParentSmallerId = UUID.fromString("01000000-0000-4000-8000-000000000001");
                var cBig2 = f.chunk(new ChunkPos(-380, -2), true); cBig2.markKeepLoaded();
                var dBig2 = HoldingFixture.data(bigParentSmallerId, List.of(smallChild));
                dBig2.bounds().set(-380 * 16.0 + 4.0, 0, -28.0, -361 * 16.0 + 8.0, 4.0, -24.0);
                cBig2.acceptHoldingSubLevel(new HoldingSubLevel(dBig2, null));
                ((HoldingChunkAccess) cBig).sablebettertps$entries().remove(bigParent);
                f.map.getHoldingSubLevel(bigParent);
                hmEngine.processChanges();
                assertTrue(f.level.cache.tickets.contains(new HoldingFixture.Cache.Entry(
                        SubLevelFootprintTicketTracker.FOOTPRINT_TICKET_TYPE,
                        new ChunkPos(-400, -2), 2, smallChild)),
                        "Small unready child must retain its own footprint ticket when oversized parent has its own group key");
            } finally {
                cfgField.set(null, prevCfg);
            }
        }
    }

    @Test void boundsTicketsAndExpiresOnlyUnrefreshedChunks(@TempDir Path dir) throws Throwable {
        WovenClasses.run(getClass(), "tickets", dir);
    }

    static void tickets(Path dir) throws Exception {
        try (var storage = new SubLevelStorage(dir)) {
            var level = new HoldingFixture(dir, storage).level;
            var server = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedServer.class);
            var players = HoldingFixture.bare(net.minecraft.server.dedicated.DedicatedPlayerList.class);
            HoldingFixture.set(net.minecraft.server.players.PlayerList.class, players, "simulationDistance", 8);
            server.setPlayerList(players);
            level.server = server;
            var player = HoldingFixture.bare(Player.class);
            level.players = List.of(player);
            exerciseRange(level, player);
        }
    }

    private static void exerciseRange(HoldingFixture.Level level, Player player) throws Exception {
        level.cache.distanceManager = new DistanceManager(Runnable::run, Runnable::run) {
            @Override protected boolean isChunkToRemove(long pos) { return false; }
            @Override protected ChunkHolder getChunk(long pos) { return null; }
            @Override protected ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder holder, int old) { return holder; }
        };
        var tracker = new SubLevelFootprintTicketTracker();
        var footprint = new SubLevelFootprintTicketTracker.Footprint(-2, 1, 9, 1);
        var id = UUID.randomUUID();
        var active = level.cache.tickets;
        player.pos = new ChunkPos(-10, 9);
        tracker.refresh(level, id, footprint, 0);
        tracker.refresh(level, id, footprint, 11);
        assertTrue(active.isEmpty());
        level.tick = 10;
        tracker.refresh(level, id, footprint, 12);
        assertEquals(12, active.size());
        assertTrue(active.contains(new HoldingFixture.Cache.Entry(
                SubLevelFootprintTicketTracker.FOOTPRINT_TICKET_TYPE,
                new ChunkPos(9, 1), 2, id)));
        level.tick = 11;
        tracker.refresh(level, id, footprint, 12);
        player.pos = new ChunkPos(-11, 9);
        level.tick = 31;
        tracker.refresh(level, id, footprint, 12);
        tracker.expire(level, null, false);
        assertEquals(12, active.size());
        var type = dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager.SUB_LEVEL_LOADED_TICKET_TYPE;
        var pos = new ChunkPos(9, 1);
        level.cache.addRegionTicket(type, pos, 2, id);
        level.tick = 32;
        tracker.expire(level, null, false);
        assertEquals(Set.of(new HoldingFixture.Cache.Entry(type, pos, 2, id)), active);
        assertTrue(level.cache.distanceManager.hasTickets());
        level.cache.removeRegionTicket(type, pos, 2, id);
        assertFalse(level.cache.distanceManager.hasTickets());
        player.pos = new ChunkPos(0, 1);
        tracker.refresh(level, id, footprint, 12);
        tracker.expire(level, id, false);
        assertTrue(active.isEmpty());

        var shipA = UUID.fromString("00000000-0000-4000-8000-000000000001");
        var shipB = UUID.fromString("00000000-0000-c000-0000-000000000001");
        var sharedPos = new ChunkPos(0, 1);
        level.cache.addRegionTicket(type, sharedPos, 2, shipB);
        tracker.refresh(level, shipA, new SubLevelFootprintTicketTracker.Footprint(0, 1, 0, 1), 12);
        tracker.expire(level, shipA, false);
        assertEquals(Set.of(new HoldingFixture.Cache.Entry(type, sharedPos, 2, shipB)), active);
        tracker.refresh(level, shipA, new SubLevelFootprintTicketTracker.Footprint(0, 1, 0, 1), 12);
        tracker.expire(level, null, true);
        assertEquals(Set.of(new HoldingFixture.Cache.Entry(type, sharedPos, 2, shipB)), active);
        level.cache.removeRegionTicket(type, sharedPos, 2, shipB);
        assertTrue(active.isEmpty());

        final class TestChunkMap extends ChunkMap {
            DistanceManager dm;
            private TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, null, 0, false); }
            @Override public DistanceManager getDistanceManager() { return dm; }
        }
        var chunkMap = HoldingFixture.bare(TestChunkMap.class);
        chunkMap.dm = level.cache.distanceManager;
        HoldingFixture.set(ServerChunkCache.class, level.cache, "chunkMap", chunkMap);
        var worldFootprint = new SubLevelFootprintTicketTracker.Footprint(-12, -5, -1, -5);
        var playerTicket = TicketType.create("player_sim", Comparator.comparingLong(ChunkPos::toLong));
        for (int x = -12; x <= -8; x++) {
            var p = new ChunkPos(x, -5);
            level.cache.distanceManager.addRegionTicket(playerTicket, p, 1, p);
        }
        level.cache.distanceManager.runAllUpdates(chunkMap);
        player.pos = new ChunkPos(-10, -5);
        var oversized = UUID.randomUUID();
        tracker.refresh(level, oversized, worldFootprint, 11);
        assertEquals(7, active.size());
        level.cache.distanceManager.runAllUpdates(chunkMap);
        for (int x = -12; x <= -1; x++) {
            assertTrue(dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager.isChunkLoadedEnough(level, x, -5));
        }
        tracker.expire(level, oversized, false);
        assertTrue(active.isEmpty());

        var overhangQueries = new java.util.concurrent.atomic.AtomicInteger();
        var countingDm = new DistanceManager(Runnable::run, Runnable::run) {
            @Override protected boolean isChunkToRemove(long pos) { return false; }
            @Override protected ChunkHolder getChunk(long pos) { return null; }
            @Override protected ChunkHolder updateChunkScheduling(long pos, int l, ChunkHolder holder, int old) { return holder; }
            @Override public boolean inBlockTickingRange(long key) {
                overhangQueries.incrementAndGet();
                return false;
            }
        };
        level.cache.distanceManager = countingDm;
        chunkMap.dm = countingDm;
        player.pos = new ChunkPos(-1, -1);
        tracker.refresh(level, UUID.randomUUID(), new SubLevelFootprintTicketTracker.Footprint(-128, -128, -1, -1), 256);
        assertTrue(active.isEmpty());
        assertEquals(257, overhangQueries.get());

        // Overlapping multi-member 64x64 footprints must not scan full 8192 cells on first oversized warning
        overhangQueries.set(0);
        player.pos = new ChunkPos(-65, -65);
        var overlap64 = new SubLevelFootprintTicketTracker.Footprint(-128, -128, -65, -65);
        tracker.refreshGroup(level, UUID.randomUUID(), List.of(overlap64, overlap64), 256);
        assertTrue(active.isEmpty());
        assertEquals(257, overhangQueries.get());

        // Differential permutation check for cap=1 across [covered, uncovered] and [uncovered, covered] + Integer.MAX_VALUE cap
        var mixedDm = new DistanceManager(Runnable::run, Runnable::run) {
            @Override protected boolean isChunkToRemove(long p) { return false; }
            @Override protected ChunkHolder getChunk(long p) { return null; }
            @Override protected ChunkHolder updateChunkScheduling(long p, int l, ChunkHolder holder, int old) { return holder; }
            @Override public boolean inBlockTickingRange(long key) {
                return key == ChunkPos.asLong(-201, -5);
            }
        };
        level.cache.distanceManager = mixedDm;
        chunkMap.dm = mixedDm;
        player.pos = new ChunkPos(-201, -5);
        var covFp = new SubLevelFootprintTicketTracker.Footprint(-201, -5, -201, -5);
        var uncovFp = new SubLevelFootprintTicketTracker.Footprint(-200, -5, -200, -5);
        for (var perm : List.of(List.of(covFp, uncovFp), List.of(uncovFp, covFp))) {
            var permTracker = new SubLevelFootprintTicketTracker();
            var permId = UUID.randomUUID();
            permTracker.refreshGroup(level, permId, perm, 1);
            assertEquals(Set.of(new HoldingFixture.Cache.Entry(
                    SubLevelFootprintTicketTracker.FOOTPRINT_TICKET_TYPE,
                    new ChunkPos(-200, -5), 2, permId)), Set.copyOf(active));
            permTracker.expire(level, permId, false);
            assertTrue(active.isEmpty());
        }
        var maxCapId = UUID.randomUUID();
        var maxCapTracker = new SubLevelFootprintTicketTracker();
        assertDoesNotThrow(() -> maxCapTracker.refreshGroup(level, maxCapId, List.of(covFp, uncovFp), Integer.MAX_VALUE));
        assertEquals(2, active.size());
        maxCapTracker.expire(level, maxCapId, false);
        assertTrue(active.isEmpty());
    }

    private static final class Player extends net.minecraft.server.level.ServerPlayer {
        ChunkPos pos;
        private Player() { super(null, null, null, null); }
        @Override public boolean isSpectator() { return false; }
        @Override public ChunkPos chunkPosition() { return pos; }
    }
}

// Formal-Spec: formal/SableBetterTpsVerify/TrackingSinglePass.lean sha256:771ce8cee9a9b20fe5a2eb8419206c37ab9703edb2689a2e9d0df1c9fdbb96a7
package com.moepus.sablebettertps.tracking;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelTrackingPlugin;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotInfoDualPacket;
import dev.ryanhcode.sable.network.packets.tcp.ClientboundChangeBoundsSubLevelPacket;
import dev.ryanhcode.sable.network.packets.tcp.ClientboundRecentlySplitSubLevelPacket;
import dev.ryanhcode.sable.network.udp.SableUDPServer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import foundry.veil.api.network.VeilPacketManager;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.*;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.joml.Vector3dc;

public final class SubLevelTrackingEngine {
    public interface Access {
        ServerLevel sablebettertps$level();
        List<SubLevel> sablebettertps$additionQueue();
        Set<UUID> sablebettertps$currentlyUpdatingPlayers();
        Set<UUID> sablebettertps$pluginNeededPlayers();
        List<SubLevelTrackingPlugin> sablebettertps$plugins();
        int sablebettertps$interpolationTick();
        int sablebettertps$nextInterpolationTick();
        long sablebettertps$lastSendMs();
        void sablebettertps$setLastSendMs(long lastSendMs);
        boolean sablebettertps$shouldLoad(Player player, Vector3dc position);
        void sablebettertps$sendFullSync(ServerPlayer player, ServerSubLevel ship, CustomPacketPayload extra);
        void sablebettertps$sendRemoval(VeilPacketManager.PacketSink sink, ServerSubLevel ship);
        long sablebettertps$subLevelLong(ServerSubLevel ship, SubLevelContainer container);
    }

    public static final class TickFrame {
        final boolean root;
        final Object2ObjectOpenHashMap<UUID, PlayerUpdates> players;
        final PlayerUpdates.StagedFrame staged;
        final ObjectArrayList<Object> removals;
        List<? extends SubLevel> ships;

        TickFrame(boolean root, Object2ObjectOpenHashMap<UUID, PlayerUpdates> players,
                  PlayerUpdates.StagedFrame staged, ObjectArrayList<Object> removals) {
            this.root = root;
            this.players = players;
            this.staged = staged;
            this.removals = removals;
        }

        public ObjectArrayList<Object> removals() {
            return removals;
        }
    }

    private final Object2ObjectOpenHashMap<UUID, PlayerUpdates> players = new Object2ObjectOpenHashMap<>();
    private final PlayerUpdates.StagedFrame staged = new PlayerUpdates.StagedFrame();
    private final ObjectArrayList<Object> rootRemovals = new ObjectArrayList<>();
    private final TickFrame rootTickFrame = new TickFrame(true, players, staged, rootRemovals);
    private final ObjectArrayList<PlayerUpdates.OutboundFrame> deferred = new ObjectArrayList<>();
    private int tickDepth;

    public TickFrame beginTick(Access access, SubLevelContainer container) {
        boolean rootFrame = tickDepth++ == 0;
        TickFrame frame = rootFrame
                ? rootTickFrame
                : new TickFrame(false, new Object2ObjectOpenHashMap<>(), new PlayerUpdates.StagedFrame(), new ObjectArrayList<>());
        try {
            var framePlayers = frame.players;
            var level = access.sablebettertps$level();
            var additionQueue = access.sablebettertps$additionQueue();
            var levelPlayers = level.players();
            for (int i = 0; i < levelPlayers.size(); i++) {
                var player = levelPlayers.get(i);
                if (player.serverLevel() == level && !player.hasDisconnected()) {
                    UUID id = player.getUUID();
                    var u = framePlayers.computeIfAbsent(id, k -> new PlayerUpdates());
                    u.uuid = id;
                    u.player = player;
                }
            }
            framePlayers.values().removeIf(updates -> updates.player == null);
            for (int i = 0; i < additionQueue.size(); i++) {
                var ship = (ServerSubLevel) additionQueue.get(i);
                if (ship.isRemoved()) continue;
                var tracking = ship.getTrackingPlayers();
                var pos = ship.logicalPose().position();
                for (var updates : framePlayers.values()) {
                    if (access.sablebettertps$shouldLoad(updates.player, pos)) tracking.add(updates.uuid);
                }
                var from = ship.getSplitFromSubLevel();
                var extra = from != null && container.getSubLevel(from) != null
                        ? new ClientboundRecentlySplitSubLevelPacket(ship.getUniqueId(), from, ship.getSplitFromPose()) : null;
                for (var it = tracking.iterator(); it.hasNext();) {
                    var updates = framePlayers.get(it.next());
                    if (updates == null || updates.player.serverLevel() != level || updates.player.hasDisconnected()) it.remove();
                    else access.sablebettertps$sendFullSync(updates.player, ship, extra);
                }
                ship.clearSplitFrom();
            }
            additionQueue.clear();

            var ships = container.getAllSubLevels();
            frame.ships = ships;
            var server = level.getServer();
            var playerList = server != null ? server.getPlayerList() : null;
            for (int i = 0; i < ships.size(); i++) {
                var ship = (ServerSubLevel) ships.get(i);
                if (ship.isRemoved()) continue;
                var tracking = ship.getTrackingPlayers();
                var pos = ship.logicalPose().position();
                for (var it = tracking.iterator(); it.hasNext();) {
                    UUID uuid = it.next();
                    var updates = framePlayers.get(uuid);
                    if (updates == null) {
                        var online = playerList != null ? playerList.getPlayer(uuid) : null;
                        if (online == null || online.hasDisconnected() || online.serverLevel() != level) {
                            it.remove();
                        } else if (!access.sablebettertps$shouldLoad(online, pos)) {
                            frame.removals.add(online);
                            frame.removals.add(ship);
                            it.remove();
                        }
                    } else if (!access.sablebettertps$shouldLoad(updates.player, pos)) {
                        frame.removals.add(updates.player);
                        frame.removals.add(ship);
                        it.remove();
                    }
                }
            }
            return frame;
        } catch (Throwable t) {
            endTick(frame);
            throw t;
        }
    }

    public void finishTick(Access access, SubLevelContainer container, TickFrame frame) {
        var framePlayers = frame.players;
        var frameStaged = frame.staged;
        boolean rootFrame = frame.root;
        ServerLevel level = access.sablebettertps$level();
        Set<UUID> currentlyUpdatingPlayers = access.sablebettertps$currentlyUpdatingPlayers();
        Set<UUID> pluginNeededPlayers = access.sablebettertps$pluginNeededPlayers();
        List<SubLevelTrackingPlugin> plugins = access.sablebettertps$plugins();

        var ships = frame.ships;
        int activePlayerCount = framePlayers.size();
        for (int i = 0; i < ships.size(); i++) {
            var ship = (ServerSubLevel) ships.get(i);
            if (ship.isRemoved()) continue;
            var tracking = ship.getTrackingPlayers();
            var pos = ship.logicalPose().position();
            if (activePlayerCount > 0 && (!(tracking instanceof Set<?>) || tracking.size() < activePlayerCount)) {
                for (var updates : framePlayers.values()) {
                    var player = updates.player;
                    if (access.sablebettertps$shouldLoad(player, pos) && !tracking.contains(updates.uuid)) {
                        tracking.add(updates.uuid);
                        access.sablebettertps$sendFullSync(player, ship, null);
                    }
                }
            }
        }

        // Classify motion/stop and freeze primitive pose/velocity BEFORE invoking tracking plugins without allocating payload objects.
        for (var sub : ships) {
            var ship = (ServerSubLevel) sub;
            if (ship.isRemoved()) continue;
            var bounds = ship.getPlot().getBoundingBox();
            if (!bounds.equals(ship.lastNetworkedBoundingBox())) {
                ship.lastNetworkedBoundingBox().set(bounds);
                ship.playerSink().sendPacket(new ClientboundChangeBoundsSubLevelPacket(
                        access.sablebettertps$subLevelLong(ship, container), bounds));
            }
            var pose = ship.logicalPose();
            boolean moving = !pose.withinTolerance(ship.lastNetworkedPose(), 0.015 / 16, Math.toRadians(0.015));
            if (moving) {
                ship.lastNetworkedPose().set(pose);
                ship.setLastNetworkedStopped(false);
                frameStaged.stageMove(ship, access.sablebettertps$subLevelLong(ship, container),
                        pose, ship.latestLinearVelocity, ship.latestAngularVelocity);
            } else if (!ship.getLastNetworkedStopped()) {
                ship.setLastNetworkedStopped(true);
                frameStaged.stageStop(ship, access.sablebettertps$subLevelLong(ship, container));
            }
        }

        long now = System.currentTimeMillis();
        long lastSendMs = access.sablebettertps$lastSendMs();
        int elapsed = lastSendMs == -1 ? (int) (1000 / level.getServer().tickRateManager().tickrate()) : (int) (now - lastSendMs);
        access.sablebettertps$setLastSendMs(now);
        Set<UUID> frameNeeded = rootFrame ? pluginNeededPlayers : new HashSet<>();
        frameNeeded.clear();
        for (var plugin : plugins) for (var uuid : plugin.neededPlayers()) frameNeeded.add(uuid);
        int tickId = access.sablebettertps$nextInterpolationTick();
        PlayerUpdates.OutboundFrame deferredSlot = null;
        if (!rootFrame) {
            deferredSlot = new PlayerUpdates.OutboundFrame(elapsed, tickId);
            deferred.add(deferredSlot);
        }
        Set<UUID> preUpdating = plugins.isEmpty() ? null : new HashSet<>(currentlyUpdatingPlayers);
        if (!plugins.isEmpty()) {
            currentlyUpdatingPlayers.addAll(frameNeeded);
            if (!framePlayers.isEmpty()) {
                for (int i = 0, n = frameStaged.size(); i < n; i++) {
                    var ship = frameStaged.ship(i);
                    if (ship.isRemoved() || container.getSubLevel(ship.getUniqueId()) != ship) continue;
                    for (var uuid : ship.getTrackingPlayers()) {
                        var u = framePlayers.get(uuid);
                        if (u != null && u.player != null) currentlyUpdatingPlayers.add(uuid);
                    }
                }
            }
        }
        int expectedNextTick = access.sablebettertps$interpolationTick();
        for (var plugin : plugins) plugin.sendTrackingData(tickId);
        boolean hadNestedTick = access.sablebettertps$interpolationTick() != expectedNextTick;
        if (!hadNestedTick && preUpdating != null) {
            currentlyUpdatingPlayers.clear();
            currentlyUpdatingPlayers.addAll(preUpdating);
        }

        Set<UUID> activeUpdating = hadNestedTick && preUpdating != null ? preUpdating : currentlyUpdatingPlayers;
        if (!framePlayers.isEmpty()) {
            for (int i = 0, n = frameStaged.size(); i < n; i++) {
                var ship = frameStaged.ship(i);
                if (ship.isRemoved() || container.getSubLevel(ship.getUniqueId()) != ship) continue;
                var tracking = ship.getTrackingPlayers();
                if (tracking.isEmpty()) continue;
                boolean moving = frameStaged.isMoving(i);
                long plotId = frameStaged.plotId(i);
                ClientboundSableSnapshotDualPacket.Entry entry = null;
                for (var uuid : tracking) {
                    var updates = framePlayers.get(uuid);
                    if (updates == null || updates.player == null) continue;
                    activeUpdating.add(uuid);
                    if (moving) {
                        if (entry == null) entry = frameStaged.buildEntry(i);
                        updates.moves.add(entry);
                    } else {
                        updates.stops.add(plotId);
                    }
                }
            }
        }

        activeUpdating.addAll(frameNeeded);
        for (var it = activeUpdating.iterator(); it.hasNext();) {
            var id = it.next();
            var updates = framePlayers.get(id);
            if (updates == null || updates.player == null || updates.player.serverLevel() != level || updates.player.hasDisconnected()) {
                it.remove();
            } else if (!updates.pending()) {
                boolean stop = !frameNeeded.contains(id);
                if (deferredSlot != null) {
                    deferredSlot.recordIdle(updates.player, stop);
                } else {
                    updates.player.connection.send(new ClientboundCustomPayloadPacket(
                            new ClientboundSableSnapshotInfoDualPacket(elapsed, tickId, stop)));
                }
                if (stop) it.remove();
            }
        }

        SableUDPServer udp = deferredSlot == null ? SableUDPServer.getServer(level.getServer()) : null;
        for (var updates : framePlayers.values()) {
            if (updates.pending() && updates.player != null && updates.player.serverLevel() == level && !updates.player.hasDisconnected()) {
                if (deferredSlot != null) deferredSlot.recordBatch(updates);
                else updates.send(udp, elapsed, tickId);
            }
        }
        if (rootFrame && !deferred.isEmpty()) {
            SableUDPServer flushUdp = SableUDPServer.getServer(level.getServer());
            for (int i = 0; i < deferred.size(); i++) {
                deferred.get(i).flush(level, flushUdp);
            }
            deferred.clear();
        }
    }

    public void endTick(TickFrame frame) {
        if (--tickDepth == 0) {
            deferred.clear();
        }
        frame.ships = null;
        frame.removals.clear();
        frame.staged.clear();
        for (var updates : frame.players.values()) updates.clear();
    }

    public void purgePlayer(Access access, SubLevelContainer container, UUID playerUuid) {
        players.remove(playerUuid);
        PlayerTrackingPurger.purgePlayer(playerUuid, access.sablebettertps$currentlyUpdatingPlayers(),
                container.getAllSubLevels(), access.sablebettertps$additionQueue());
    }
}

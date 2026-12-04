// Formal-Spec: formal/SableBetterTpsVerify/TrackingSinglePass.lean sha256:771ce8cee9a9b20fe5a2eb8419206c37ab9703edb2689a2e9d0df1c9fdbb96a7
package com.moepus.sablebettertps.tracking;

import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotInfoDualPacket;
import dev.ryanhcode.sable.network.packets.tcp.ClientboundStopMovingSubLevelPacket;
import dev.ryanhcode.sable.network.udp.SableUDPServer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.joml.Vector3dc;
import org.joml.Vector3f;

public final class PlayerUpdates {
    public static final class OutboundFrame {
        private record IdleNotice(ServerPlayer player, ClientboundSableSnapshotInfoDualPacket info) {}
        private record SnapshotBatch(ServerPlayer player, long[] stops,
                                     List<ClientboundSableSnapshotDualPacket.Entry> moves) {}

        private final int elapsed;
        private final int tickId;
        private final List<IdleNotice> idles = new ObjectArrayList<>();
        private final List<SnapshotBatch> batches = new ObjectArrayList<>();

        public OutboundFrame(int elapsed, int tickId) {
            this.elapsed = elapsed;
            this.tickId = tickId;
        }

        public void recordIdle(ServerPlayer player, boolean stop) {
            idles.add(new IdleNotice(player, new ClientboundSableSnapshotInfoDualPacket(elapsed, tickId, stop)));
        }

        public void recordBatch(PlayerUpdates updates) {
            batches.add(new SnapshotBatch(updates.player, updates.stops.toLongArray(), List.copyOf(updates.moves)));
        }

        public void flush(ServerLevel level, SableUDPServer udp) {
            for (int i = 0; i < idles.size(); i++) {
                var idle = idles.get(i);
                if (idle.player != null && idle.player.serverLevel() == level && !idle.player.hasDisconnected()) {
                    idle.player.connection.send(new ClientboundCustomPayloadPacket(idle.info));
                }
            }
            for (int i = 0; i < batches.size(); i++) {
                var batch = batches.get(i);
                if (batch.player != null && batch.player.serverLevel() == level && !batch.player.hasDisconnected()) {
                    dispatchBatch(batch.player, batch.stops, batch.stops.length, batch.moves, udp, elapsed, tickId);
                }
            }
        }
    }

    public static final class StagedFrame {
        private static final int POSE_STRIDE = 10;
        private static final int VEL_STRIDE = 6;
        private ServerSubLevel[] ships = new ServerSubLevel[32];
        private long[] plotIds = new long[32];
        private boolean[] moving = new boolean[32];
        private double[] poses = new double[32 * POSE_STRIDE];
        private float[] velocities = new float[32 * VEL_STRIDE];
        private int size;

        public int size() { return size; }
        public ServerSubLevel ship(int index) { return ships[index]; }
        public long plotId(int index) { return plotIds[index]; }
        public boolean isMoving(int index) { return moving[index]; }

        private int reserveSlot(ServerSubLevel ship, long plotId, boolean isMoving) {
            int idx = size;
            if (idx == ships.length) {
                int nextCap = Math.max(32, ships.length << 1);
                ships = Arrays.copyOf(ships, nextCap);
                plotIds = Arrays.copyOf(plotIds, nextCap);
                moving = Arrays.copyOf(moving, nextCap);
                poses = Arrays.copyOf(poses, Math.multiplyExact(nextCap, POSE_STRIDE));
                velocities = Arrays.copyOf(velocities, Math.multiplyExact(nextCap, VEL_STRIDE));
            }
            ships[idx] = ship;
            plotIds[idx] = plotId;
            moving[idx] = isMoving;
            size = idx + 1;
            return idx;
        }

        public void stageStop(ServerSubLevel ship, long plotId) {
            reserveSlot(ship, plotId, false);
        }

        public void stageMove(ServerSubLevel ship, long plotId, Pose3dc pose, Vector3dc linear, Vector3dc angular) {
            int idx = reserveSlot(ship, plotId, true);
            int p = idx * POSE_STRIDE;
            var pos = pose.position();
            var rot = pose.orientation();
            var rp = pose.rotationPoint();
            poses[p] = pos.x(); poses[p + 1] = pos.y(); poses[p + 2] = pos.z();
            poses[p + 3] = rot.x(); poses[p + 4] = rot.y(); poses[p + 5] = rot.z(); poses[p + 6] = rot.w();
            poses[p + 7] = rp.x(); poses[p + 8] = rp.y(); poses[p + 9] = rp.z();
            int v = idx * VEL_STRIDE;
            velocities[v] = (float) linear.x();
            velocities[v + 1] = (float) linear.y();
            velocities[v + 2] = (float) linear.z();
            velocities[v + 3] = (float) angular.x();
            velocities[v + 4] = (float) angular.y();
            velocities[v + 5] = (float) angular.z();
        }

        public ClientboundSableSnapshotDualPacket.Entry buildEntry(int index) {
            var poseCopy = new Pose3d(ships[index].lastNetworkedPose());
            int p = index * POSE_STRIDE;
            poseCopy.position().set(poses[p], poses[p + 1], poses[p + 2]);
            poseCopy.orientation().set(poses[p + 3], poses[p + 4], poses[p + 5], poses[p + 6]);
            poseCopy.rotationPoint().set(poses[p + 7], poses[p + 8], poses[p + 9]);
            int v = index * VEL_STRIDE;
            return new ClientboundSableSnapshotDualPacket.Entry(
                    plotIds[index],
                    poseCopy,
                    new Vector3f(velocities[v], velocities[v + 1], velocities[v + 2]),
                    new Vector3f(velocities[v + 3], velocities[v + 4], velocities[v + 5]));
        }

        public void clear() {
            Arrays.fill(ships, 0, size, null);
            if (ships.length > 1024 && size <= 64) {
                ships = new ServerSubLevel[256];
                plotIds = new long[256];
                moving = new boolean[256];
                poses = new double[256 * POSE_STRIDE];
                velocities = new float[256 * VEL_STRIDE];
            }
            size = 0;
        }
    }

    public UUID uuid;
    public ServerPlayer player;
    public boolean expectsSnapshot;
    public final ObjectArrayList<ClientboundSableSnapshotDualPacket.Entry> moves = new ObjectArrayList<>();
    public final LongArrayList stops = new LongArrayList();

    public boolean pending() { return !moves.isEmpty() || !stops.isEmpty(); }

    public void clear() {
        if (moves.size() <= 16) moves.trim(256);
        if (stops.size() <= 16) stops.trim(256);
        moves.clear();
        stops.clear();
        player = null;
        expectsSnapshot = false;
    }

    public void send(SableUDPServer udp, int elapsed, int tick) {
        dispatchBatch(player, stops.elements(), stops.size(), moves, udp, elapsed, tick);
    }

    private static void dispatchBatch(ServerPlayer player, long[] stopsArr, int stopsLen,
                                      List<ClientboundSableSnapshotDualPacket.Entry> moves,
                                      SableUDPServer udp, int elapsed, int tick) {
        for (int i = 0; i < stopsLen; i++)
            player.connection.send(new ClientboundCustomPayloadPacket(new ClientboundStopMovingSubLevelPacket(stopsArr[i])));

        boolean connected = udp != null && udp.isConnectedTo(player);
        var info = new ClientboundSableSnapshotInfoDualPacket(elapsed, tick, false);
        if (connected) udp.sendUDPPacket(player, info, true);
        for (int i = 0; i < moves.size(); i += 16) {
            // The encoder may run after this tick's collection buffer has been cleared.
            var packet = new ClientboundSableSnapshotDualPacket(tick, List.copyOf(moves.subList(i, Math.min(i + 16, moves.size()))));
            if (connected) udp.sendUDPPacket(player, packet, true);
            else player.connection.send(new ClientboundBundlePacket(List.of(
                    new ClientboundCustomPayloadPacket(info), new ClientboundCustomPayloadPacket(packet))));
        }
    }
}

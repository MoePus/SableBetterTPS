package com.moepus.sablebettertps.migration.engine;

import dev.ryanhcode.sable.SableClient;
import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.network.client.ClientSableInterpolationState;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotInfoDualPacket;
import dev.ryanhcode.sable.network.udp.SableUDPPacket;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Coordinates client-side dimension epoch tracking, post-dimension-change UDP snapshot gating, and
 * interpolation state resets so out-of-order in-flight UDP physics snapshots from a previous
 * dimension cannot poison the new dimension's interpolation clock.
 */
public final class ClientDimensionGuard {
    public static final long UDP_POST_SWITCH_GRACE_NANOS = 500_000_000L;

    private static final AtomicLong CLIENT_DIMENSION_EPOCH = new AtomicLong(0L);
    private static volatile long lastDimensionChangeNanos = 0L;

    private ClientDimensionGuard() {}

    public interface InterpolationResettable {
        void sablebettertps$resetInterpolation();
    }

    public static long currentEpoch() {
        return CLIENT_DIMENSION_EPOCH.get();
    }

    public static void onClientLevelChange(@Nullable ClientLevel previousLevel, @Nullable ClientLevel nextLevel) {
        CLIENT_DIMENSION_EPOCH.incrementAndGet();
        lastDimensionChangeNanos = System.nanoTime();
        SableClient.NETWORK_EVENT_LOOP.clear();
        resetContainerInterpolation(previousLevel);
        resetContainerInterpolation(nextLevel);
    }

    /**
     * Returns {@code true} while the client is inside the post-dimension-change UDP quiet window.
     */
    public static boolean isInUdpGraceWindow() {
        long switchedAt = lastDimensionChangeNanos;
        return switchedAt != 0L && (System.nanoTime() - switchedAt) < UDP_POST_SWITCH_GRACE_NANOS;
    }

    /**
     * Returns {@code true} if an incoming UDP physics snapshot/info packet should be dropped to
     * prevent late out-of-order packets from the previous dimension from poisoning the new
     * dimension's {@link ClientSableInterpolationState}. Authentication and keep-alive UDP packets
     * are never dropped.
     */
    public static boolean shouldDropUdpPacket(@Nullable SableUDPPacket packet) {
        if (!isInUdpGraceWindow()) {
            return false;
        }
        return packet instanceof ClientboundSableSnapshotDualPacket
                || packet instanceof ClientboundSableSnapshotInfoDualPacket;
    }

    public static void resetContainerInterpolation(@Nullable ClientLevel level) {
        if (level == null) {
            return;
        }
        ClientSubLevelContainer container = SubLevelContainer.getContainer(level);
        if (container == null) {
            return;
        }
        ClientSableInterpolationState interpolation = container.getInterpolation();
        if (interpolation instanceof InterpolationResettable resettable) {
            resettable.sablebettertps$resetInterpolation();
        }
    }
}

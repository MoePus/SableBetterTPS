package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.spi.EdgeKind;
import dev.ryanhcode.sable.api.physics.PhysicsPipelineBody;
import dev.ryanhcode.sable.api.physics.constraint.FreeConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopeHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopePhysicsObject;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3dc;

/**
 * Runtime registry tracking active Rapier constraints and ropes per {@link ServerLevel} so
 * explicit structural connectivity can inspect physics joints and sever external tethers without
 * scanning world space.
 *
 * <p>Joints owned by block entities or external mods are reconstructed on the destination dimension
 * when those block entities or {@link com.moepus.sablebettertps.api.migration.spi.StructureMigrationContributor}
 * implementations restore; standalone unmanaged Rapier joints without a backing owner are not
 * serialized by this registry.
 */
public final class RapierConstraintRegistry {
    private static final Map<ServerLevel, LevelEntries> BY_LEVEL = new WeakHashMap<>();

    private RapierConstraintRegistry() {}

    public record ConstraintEntry(
            @Nullable UUID bodyA,
            @Nullable UUID bodyB,
            EdgeKind kind,
            PhysicsConstraintHandle handle
    ) {}

    public interface RopeEndpoints {
        @Nullable RopeHandle sablebettertps$ropeHandle();
        @Nullable UUID sablebettertps$startId();
        @Nullable UUID sablebettertps$endId();
    }

    public record RopeEntry(
            RopePhysicsObject rope,
            RopeHandle handle
    ) {
        boolean current() {
            return rope.isActive() && ((RopeEndpoints) rope).sablebettertps$ropeHandle() == handle;
        }
    }

    private static final class LevelEntries {
        final ObjectArrayList<ConstraintEntry> constraints = new ObjectArrayList<>();
        final ObjectArrayList<RopeEntry> ropes = new ObjectArrayList<>();
    }

    public static synchronized void recordConstraint(
            ServerLevel level,
            @Nullable PhysicsPipelineBody body1,
            @Nullable PhysicsPipelineBody body2,
            PhysicsConstraintConfiguration<?> config,
            @Nullable PhysicsConstraintHandle handle
    ) {
        if (level == null || handle == null) {
            return;
        }
        UUID idA = body1 instanceof ServerSubLevel sub ? sub.getUniqueId() : null;
        UUID idB = body2 instanceof ServerSubLevel sub ? sub.getUniqueId() : null;
        if (idA == null && idB == null) {
            return;
        }
        EdgeKind kind = (config instanceof FreeConstraintConfiguration)
                ? EdgeKind.DETACHABLE_TETHER
                : EdgeKind.RIGID_COMPONENT;
        LevelEntries entries = BY_LEVEL.computeIfAbsent(level, ignored -> new LevelEntries());
        entries.constraints.add(new ConstraintEntry(idA, idB, kind, handle));
    }

    public static synchronized void recordRope(
            ServerLevel level,
            @Nullable RopePhysicsObject rope,
            @Nullable RopeHandle handle
    ) {
        if (level == null || rope == null || handle == null) {
            return;
        }
        LevelEntries entries = BY_LEVEL.computeIfAbsent(level, ignored -> new LevelEntries());
        entries.ropes.add(new RopeEntry(rope, handle));
    }

    public static synchronized void onSubLevelRemoved(ServerLevel level, ServerSubLevel subLevel) {
        if (level == null || subLevel == null) {
            return;
        }
        LevelEntries entries = BY_LEVEL.get(level);
        if (entries == null) {
            return;
        }
        UUID id = subLevel.getUniqueId();
        for (int i = entries.constraints.size() - 1; i >= 0; i--) {
            ConstraintEntry e = entries.constraints.get(i);
            if (!e.handle().isValid() || id.equals(e.bodyA()) || id.equals(e.bodyB())) {
                entries.constraints.remove(i);
            }
        }
        for (int i = entries.ropes.size() - 1; i >= 0; i--) {
            if (!entries.ropes.get(i).current()) {
                entries.ropes.remove(i);
            }
        }
    }

    public static synchronized void onLevelDisposed(ServerLevel level) {
        if (level != null) {
            BY_LEVEL.remove(level);
        }
    }

    public static synchronized void clearAll() {
        BY_LEVEL.clear();
    }

    /**
     * Emits all active Rapier constraint and rope edges touching {@code source} into {@code sink}.
     */
    public static synchronized void collectEdges(
            ServerLevel level,
            ServerSubLevel source,
            EdgeConsumer consumer
    ) {
        LevelEntries entries = BY_LEVEL.get(level);
        if (entries == null) {
            return;
        }
        UUID sourceId = source.getUniqueId();
        var pos = source.logicalPose().position();
        long sourceAnchor = BlockPos.asLong((int) Math.floor(pos.x()), (int) Math.floor(pos.y()), (int) Math.floor(pos.z()));

        for (int i = entries.constraints.size() - 1; i >= 0; i--) {
            ConstraintEntry entry = entries.constraints.get(i);
            if (!entry.handle().isValid()) {
                entries.constraints.remove(i);
                continue;
            }
            if (sourceId.equals(entry.bodyA())) {
                if (entry.bodyB() != null) {
                    consumer.acceptSubLevel(entry.bodyB(), entry.kind(), sourceAnchor, entry.handle(), null);
                } else {
                    consumer.acceptWorldAnchor(entry.kind(), sourceAnchor, entry.handle(), null);
                }
            } else if (sourceId.equals(entry.bodyB())) {
                if (entry.bodyA() != null) {
                    consumer.acceptSubLevel(entry.bodyA(), entry.kind(), sourceAnchor, entry.handle(), null);
                } else {
                    consumer.acceptWorldAnchor(entry.kind(), sourceAnchor, entry.handle(), null);
                }
            }
        }

        collectRopes(entries, sourceId, sourceAnchor, consumer);
    }

    private static void collectRopes(LevelEntries entries, UUID sourceId, long sourceAnchor, EdgeConsumer consumer) {
        for (int i = entries.ropes.size() - 1; i >= 0; i--) {
            RopeEntry entry = entries.ropes.get(i);
            if (!entry.current()) {
                entries.ropes.remove(i);
                continue;
            }
            RopeEndpoints ends = (RopeEndpoints) entry.rope();
            UUID start = ends.sablebettertps$startId();
            UUID end = ends.sablebettertps$endId();
            boolean fromStart = sourceId.equals(start);
            if (!fromStart && !sourceId.equals(end)) continue;
            UUID other = fromStart ? end : start;
            if (sourceId.equals(other)) continue;
            long anchor = ropeAnchorPos(entry.rope(), fromStart, sourceAnchor);
            if (other == null) {
                // World or not yet attached: neither proves this is an internal tether.
                consumer.acceptWorldAnchor(EdgeKind.DETACHABLE_TETHER, anchor, null, entry.handle());
            } else {
                consumer.acceptSubLevel(other, EdgeKind.DETACHABLE_TETHER, anchor, null, entry.handle());
            }
        }
    }

    private static long ropeAnchorPos(RopePhysicsObject rope, boolean fromStart, long fallback) {
        var pts = rope.getPoints();
        if (pts != null && !pts.isEmpty()) {
            Vector3dc p = pts.get(fromStart ? pts.size() - 1 : 0);
            return BlockPos.asLong((int) Math.floor(p.x()), (int) Math.floor(p.y()), (int) Math.floor(p.z()));
        }
        return fallback;
    }

    public interface EdgeConsumer {
        void acceptSubLevel(
                UUID targetId,
                EdgeKind kind,
                long anchorPosLong,
                @Nullable PhysicsConstraintHandle constraintHandle,
                @Nullable RopeHandle ropeHandle
        );

        void acceptWorldAnchor(
                EdgeKind kind,
                long worldPosLong,
                @Nullable PhysicsConstraintHandle constraintHandle,
                @Nullable RopeHandle ropeHandle
        );
    }
}

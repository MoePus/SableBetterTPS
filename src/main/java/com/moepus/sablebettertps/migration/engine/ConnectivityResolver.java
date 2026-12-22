package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.TetherPolicy;
import com.moepus.sablebettertps.api.migration.spi.EdgeKind;
import com.moepus.sablebettertps.api.migration.spi.EdgeSink;
import com.moepus.sablebettertps.api.migration.spi.StructureConnectivityContributor;
import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopeHandle;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Resolves explicit typed structural connectivity components starting from a root sub-level.
 *
 * <p>Sources queried:
 * <ol>
 *   <li>{@link BlockEntitySubLevelActor#sable$getConnectionDependencies()} on plot actors</li>
 *   <li>Active Rapier physics constraints and ropes tracked in {@link RapierConstraintRegistry}</li>
 *   <li>Registered {@link StructureConnectivityContributor} SPI implementations via a scoped,
 *       reusable {@link EdgeSink}</li>
 * </ol>
 *
 * <p>Never falls back to {@code loading_dependencies} or spatial bounding-box intersection.
 */
public final class ConnectivityResolver {
    private static final int BUILTIN_RAPIER = -1;

    private final ScopedEdgeSink reusableSink = new ScopedEdgeSink();
    private final FlatEdgeBuffer edgeBuffer = new FlatEdgeBuffer();
    private final RapierEdgeCollector rapierCollector = new RapierEdgeCollector();

    public record Resolution(
            ObjectLinkedOpenHashSet<UUID> componentIds,
            ObjectArrayList<UUID> unloadedMemberIds,
            @Nullable BlockPos rigidWorldAnchorPos,
            @Nullable BlockPos blockingTetherPos,
            ObjectArrayList<SeverableTether> tethersToSever
    ) {
        public boolean hasRigidWorldAnchor() {
            return rigidWorldAnchorPos != null;
        }

        public boolean hasBlockingTether() {
            return blockingTetherPos != null;
        }
    }

    public record SeverableTether(
            ServerSubLevel source,
            int contributorIndex,
            @Nullable StructureConnectivityContributor contributor,
            @Nullable UUID targetSubLevelId,
            long anchorPosLong,
            @Nullable PhysicsConstraintHandle constraintHandle,
            @Nullable RopeHandle ropeHandle
    ) {
        public void sever(ServerLevel level) {
            if (contributor != null) {
                contributor.severEdge(level, source, targetSubLevelId, anchorPosLong);
            } else if (constraintHandle != null) {
                if (constraintHandle.isValid()) {
                    constraintHandle.remove();
                }
            } else if (ropeHandle != null) {
                ropeHandle.remove();
            }
        }
    }

    public Resolution resolve(
            ServerLevel level,
            UUID rootId,
            boolean includeConnected,
            TetherPolicy tetherPolicy,
            MigrationQueryImpl sharedQuery
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(rootId, "rootId");
        Objects.requireNonNull(tetherPolicy, "tetherPolicy");
        Objects.requireNonNull(sharedQuery, "sharedQuery");

        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        var componentIds = new ObjectLinkedOpenHashSet<UUID>();
        var unloadedMemberIds = new ObjectArrayList<UUID>();
        var queue = new ObjectArrayList<UUID>();
        componentIds.add(rootId);
        queue.add(rootId);

        List<StructureConnectivityContributor> contributors = SableStructureApi.connectivityContributors();
        edgeBuffer.clear();

        // First pass: BFS over explicit RIGID_COMPONENT edges to establish the full component.
        int head = 0;
        while (head < queue.size()) {
            UUID currentId = queue.get(head++);
            SubLevel raw = container != null ? container.getSubLevel(currentId) : null;
            if (!(raw instanceof ServerSubLevel current) || current.isRemoved()) {
                unloadedMemberIds.add(currentId);
                continue;
            }

            // (a) Built-in BlockEntitySubLevelActor connection dependencies (always RIGID_COMPONENT).
            for (BlockEntitySubLevelActor actor : current.getPlot().getBlockEntityActors()) {
                Iterable<SubLevel> deps = actor.sable$getConnectionDependencies();
                if (deps == null) {
                    continue;
                }
                for (SubLevel dep : deps) {
                    if (dep == null) {
                        continue;
                    }
                    UUID depId = dep.getUniqueId();
                    if (depId != null && !depId.equals(currentId)) {
                        if (includeConnected && componentIds.add(depId)) {
                            queue.add(depId);
                        }
                    }
                }
            }

            // (b) Built-in Rapier constraint and rope registry (zero per-node closure allocation).
            rapierCollector.bind(current, currentId, edgeBuffer, componentIds, queue, includeConnected);
            try {
                RapierConstraintRegistry.collectEdges(level, current, rapierCollector);
            } finally {
                rapierCollector.clear();
            }

            // (c) External StructureConnectivityContributor SPI via scoped reusable EdgeSink.
            if (!contributors.isEmpty()) {
                sharedQuery.bind(level, current);
                try {
                    int contributorCount = contributors.size();
                    for (int i = 0; i < contributorCount; i++) {
                        StructureConnectivityContributor contributor = contributors.get(i);
                        reusableSink.open(current, i, contributor, edgeBuffer, componentIds, queue, includeConnected);
                        try {
                            contributor.collectEdges(level, current, sharedQuery, reusableSink);
                        } finally {
                            reusableSink.close();
                        }
                    }
                } finally {
                    sharedQuery.deactivate();
                }
            }
        }

        // Second pass: evaluate boundary edges (world anchors & external detachable tethers).
        BlockPos rigidWorldAnchorPos = null;
        BlockPos blockingTetherPos = null;
        var tethersToSever = new ObjectArrayList<SeverableTether>();

        int edgeCount = edgeBuffer.size();
        for (int i = 0; i < edgeCount; i++) {
            EdgeKind kind = edgeBuffer.kinds.get(i);
            UUID targetId = edgeBuffer.targetIds.get(i);
            long anchorLong = edgeBuffer.anchorPositions.getLong(i);

            if (kind == EdgeKind.SIGNAL_ONLY) {
                continue;
            }
            if (kind == EdgeKind.RIGID_COMPONENT) {
                if (targetId == null) {
                    if (rigidWorldAnchorPos == null) {
                        rigidWorldAnchorPos = BlockPos.of(anchorLong);
                    }
                }
                continue;
            }
            // DETACHABLE_TETHER: moves intact if both endpoints are inside componentIds.
            if (targetId != null && componentIds.contains(targetId)) {
                continue;
            }
            if (tetherPolicy == TetherPolicy.FAIL_ON_EXTERNAL) {
                if (blockingTetherPos == null) {
                    blockingTetherPos = BlockPos.of(anchorLong);
                }
            } else {
                tethersToSever.add(new SeverableTether(
                        edgeBuffer.sources.get(i),
                        edgeBuffer.contributorIndices.getInt(i),
                        edgeBuffer.contributors.get(i),
                        targetId,
                        anchorLong,
                        edgeBuffer.constraintHandles.get(i),
                        edgeBuffer.ropeHandles.get(i)
                ));
            }
        }

        edgeBuffer.clear();
        return new Resolution(componentIds, unloadedMemberIds, rigidWorldAnchorPos, blockingTetherPos, tethersToSever);
    }

    private static final class RapierEdgeCollector implements RapierConstraintRegistry.EdgeConsumer {
        private ServerSubLevel current;
        private UUID currentId;
        private FlatEdgeBuffer buffer;
        private ObjectLinkedOpenHashSet<UUID> componentIds;
        private ObjectArrayList<UUID> queue;
        private boolean includeConnected;

        void bind(
                ServerSubLevel current,
                UUID currentId,
                FlatEdgeBuffer buffer,
                ObjectLinkedOpenHashSet<UUID> componentIds,
                ObjectArrayList<UUID> queue,
                boolean includeConnected
        ) {
            this.current = current;
            this.currentId = currentId;
            this.buffer = buffer;
            this.componentIds = componentIds;
            this.queue = queue;
            this.includeConnected = includeConnected;
        }

        void clear() {
            this.current = null;
            this.currentId = null;
            this.buffer = null;
            this.componentIds = null;
            this.queue = null;
        }

        @Override
        public void acceptSubLevel(
                UUID targetId,
                EdgeKind kind,
                long anchorPosLong,
                @Nullable PhysicsConstraintHandle constraintHandle,
                @Nullable RopeHandle ropeHandle
        ) {
            if (targetId == null || targetId.equals(currentId)) {
                return;
            }
            if (kind == EdgeKind.RIGID_COMPONENT) {
                if (includeConnected && componentIds.add(targetId)) {
                    queue.add(targetId);
                }
            } else if (kind == EdgeKind.DETACHABLE_TETHER) {
                buffer.add(current, BUILTIN_RAPIER, null, targetId, kind, anchorPosLong,
                        constraintHandle, ropeHandle);
            }
        }

        @Override
        public void acceptWorldAnchor(
                EdgeKind kind,
                long worldPosLong,
                @Nullable PhysicsConstraintHandle constraintHandle,
                @Nullable RopeHandle ropeHandle
        ) {
            if (kind == EdgeKind.RIGID_COMPONENT || kind == EdgeKind.DETACHABLE_TETHER) {
                buffer.add(current, BUILTIN_RAPIER, null, null, kind, worldPosLong,
                        constraintHandle, ropeHandle);
            }
        }
    }

    private static final class FlatEdgeBuffer {
        final ObjectArrayList<ServerSubLevel> sources = new ObjectArrayList<>();
        final IntArrayList contributorIndices = new IntArrayList();
        final ObjectArrayList<@Nullable StructureConnectivityContributor> contributors = new ObjectArrayList<>();
        final ObjectArrayList<@Nullable UUID> targetIds = new ObjectArrayList<>();
        final ObjectArrayList<EdgeKind> kinds = new ObjectArrayList<>();
        final LongArrayList anchorPositions = new LongArrayList();
        final ObjectArrayList<@Nullable PhysicsConstraintHandle> constraintHandles = new ObjectArrayList<>();
        final ObjectArrayList<@Nullable RopeHandle> ropeHandles = new ObjectArrayList<>();

        void add(
                ServerSubLevel source,
                int contributorIndex,
                @Nullable StructureConnectivityContributor contributor,
                @Nullable UUID targetId,
                EdgeKind kind,
                long anchorPosLong,
                @Nullable PhysicsConstraintHandle constraintHandle,
                @Nullable RopeHandle ropeHandle
        ) {
            sources.add(source);
            contributorIndices.add(contributorIndex);
            contributors.add(contributor);
            targetIds.add(targetId);
            kinds.add(kind);
            anchorPositions.add(anchorPosLong);
            constraintHandles.add(constraintHandle);
            ropeHandles.add(ropeHandle);
        }

        int size() {
            return kinds.size();
        }

        void clear() {
            sources.clear();
            contributorIndices.clear();
            contributors.clear();
            targetIds.clear();
            kinds.clear();
            anchorPositions.clear();
            constraintHandles.clear();
            ropeHandles.clear();
        }
    }

    private static final class ScopedEdgeSink implements EdgeSink {
        private ServerSubLevel currentSource;
        private int contributorIndex;
        private StructureConnectivityContributor contributor;
        private FlatEdgeBuffer buffer;
        private ObjectLinkedOpenHashSet<UUID> componentIds;
        private ObjectArrayList<UUID> queue;
        private boolean includeConnected;
        private int generation;
        private boolean active;

        void open(
                ServerSubLevel source,
                int contributorIndex,
                StructureConnectivityContributor contributor,
                FlatEdgeBuffer buffer,
                ObjectLinkedOpenHashSet<UUID> componentIds,
                ObjectArrayList<UUID> queue,
                boolean includeConnected
        ) {
            this.currentSource = source;
            this.contributorIndex = contributorIndex;
            this.contributor = contributor;
            this.buffer = buffer;
            this.componentIds = componentIds;
            this.queue = queue;
            this.includeConnected = includeConnected;
            this.generation++;
            this.active = true;
        }

        void close() {
            this.active = false;
            this.currentSource = null;
            this.contributor = null;
            this.buffer = null;
            this.componentIds = null;
            this.queue = null;
        }

        private void ensureActive() {
            if (!active) {
                throw new IllegalStateException("EdgeSink accessed outside its active collectEdges callback scope (gen=" + generation + ")");
            }
        }

        @Override
        public void acceptSubLevel(UUID targetId, EdgeKind kind, long anchorPosLong) {
            ensureActive();
            Objects.requireNonNull(targetId, "targetId");
            Objects.requireNonNull(kind, "kind");
            if (targetId.equals(currentSource.getUniqueId()) || kind == EdgeKind.SIGNAL_ONLY) {
                return;
            }
            if (kind == EdgeKind.RIGID_COMPONENT) {
                if (includeConnected && componentIds.add(targetId)) {
                    queue.add(targetId);
                }
            } else if (kind == EdgeKind.DETACHABLE_TETHER) {
                buffer.add(currentSource, contributorIndex, contributor, targetId, kind, anchorPosLong, null, null);
            }
        }

        @Override
        public void acceptWorldAnchor(EdgeKind kind, long worldPosLong) {
            ensureActive();
            Objects.requireNonNull(kind, "kind");
            if (kind == EdgeKind.SIGNAL_ONLY) {
                return;
            }
            buffer.add(currentSource, contributorIndex, contributor, null, kind, worldPosLong, null, null);
        }
    }
}

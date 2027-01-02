package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.MigrationResult;
import com.moepus.sablebettertps.api.migration.MigrationStatus;
import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.TetherPolicy;
import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.api.migration.spi.StructureGroupContributor;
import com.moepus.sablebettertps.api.migration.spi.StructureGroupContributor.Placement;
import com.moepus.sablebettertps.migration.nbt.PlotNbtRemapper;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

final class GroupStaging implements StructureGroupContributor.Target, PlotNbtRemapper.PlotLookup {
    private static final String GROUPS = "sablebettertps:groups";
    static final String METADATA = "sablebettertps:metadata";

    private final ServerLevel level;
    private final boolean unpacking;
    private final SimulatedRopes.Transform ropeTransform;
    private final Map<UUID, PlotDelta> members = new HashMap<>();
    private final Long2ObjectOpenHashMap<PlotDelta> plots = new Long2ObjectOpenHashMap<>();
    private final List<Placement> placements = new ArrayList<>();
    private final List<ServerSubLevel> staged = new ArrayList<>();

    GroupStaging(ServerLevel level, boolean unpacking, List<UUID> ids, int[] xs, int[] zs, List<PlotDelta> deltas,
                 SimulatedRopes.Transform ropeTransform) {
        this.level = level;
        this.unpacking = unpacking;
        this.ropeTransform = ropeTransform;
        for (int i = 0; i < ids.size(); i++) {
            plots.put(key(xs[i], zs[i]), deltas.get(i));
            members.put(ids.get(i), deltas.get(i));
        }
    }

    private record Source(ServerLevel level, List<ServerSubLevel> members, Long2ObjectOpenHashMap<UUID> plots,
                          Supplier<Stream<CompoundTag>> tags) implements StructureGroupContributor.Source {
        @Override public Stream<CompoundTag> blockEntities() {
            return tags.get();
        }

        @Override public boolean contains(BlockPos pos) {
            return ownerAt(pos) != null;
        }

        @Nullable UUID ownerAt(BlockPos pos) {
            return plots.get(key(Math.floorDiv(pos.getX(), PlotDelta.PLOT_BLOCK_SPAN),
                    Math.floorDiv(pos.getZ(), PlotDelta.PLOT_BLOCK_SPAN)));
        }
    }

    static @Nullable MigrationResult capture(ServerLevel level, List<ServerSubLevel> members, CompoundTag root,
                                             TetherPolicy policy, Supplier<Stream<CompoundTag>> tags) {
        var plots = new Long2ObjectOpenHashMap<UUID>(members.size());
        for (var member : members) {
            var pos = member.getPlot().plotPos;
            plots.put(key(pos.x, pos.z), member.getUniqueId());
        }
        var source = new Source(level, List.copyOf(members), plots, tags);
        if (policy == TetherPolicy.FAIL_ON_EXTERNAL) {
            BlockPos blocked = SimulatedRopes.unpairedHolder(tags.get(), source::ownerAt);
            if (blocked != null) {
                return MigrationResult.failure(MigrationStatus.EXTERNAL_TETHER_BLOCKED,
                        "Unpaired rope holder", members.getFirst().getUniqueId(), blocked);
            }
        }
        if (SableStructureApi.groupContributors().isEmpty()) return null;
        var groups = new CompoundTag();
        for (var contributor : SableStructureApi.groupContributors()) {
            var data = new CompoundTag();
            BlockPos blocked = contributor.capture(source, data);
            if (blocked != null) {
                return MigrationResult.failure(MigrationStatus.EXTERNAL_TETHER_BLOCKED,
                        "External link: " + contributor.modId(), members.getFirst().getUniqueId(), blocked);
            }
            if (!data.isEmpty()) groups.put(contributor.modId(), data);
        }
        if (!groups.isEmpty()) root.put(GROUPS, groups);
        return null;
    }

    void begin(CompoundTag root) {
        CompoundTag groups = root.getCompound(GROUPS);
        var missing = new HashSet<>(groups.getAllKeys());
        for (var contributor : SableStructureApi.groupContributors()) {
            String id = contributor.modId();
            placements.add(Objects.requireNonNull(contributor.begin(this, groups.getCompound(id).copy())));
            missing.remove(id);
        }
        if (!missing.isEmpty()) throw new IllegalStateException("Missing group contributors: " + missing);
    }

    void remap(UUID owner, CompoundTag original, CompoundTag translated) {
        ropeTransform.remap(original, translated);
        for (int i = 0; i < placements.size(); i++) {
            placements.get(i).remapBlockEntity(owner, original, translated);
        }
    }

    // Record immediately after allocation, including the member whose BE load may fail.
    void allocated(ServerSubLevel sub) {
        staged.add(sub);
    }

    List<ServerSubLevel> staged() {
        return staged;
    }

    void finish() {
        var component = List.copyOf(staged);
        for (Placement placement : placements) placement.afterStaging(component);
    }

    void committed() {
        for (Placement placement : placements) {
            try {
                placement.afterCommit();
            } catch (Throwable ex) {
                LogUtils.getLogger().error("Group notification failed after commit: {}", placement.getClass(), ex);
            }
        }
    }

    void rollback() {
        for (Placement placement : placements.reversed()) {
            try {
                placement.rollback();
            } catch (Throwable ex) {
                LogUtils.getLogger().error("Unable to roll back group contributor {}", placement.getClass(), ex);
            }
        }
    }

    @Override public ServerLevel level() { return level; }
    @Override public boolean unpacking() { return unpacking; }
    @Override public PlotDelta delta(UUID id) { return Objects.requireNonNull(members.get(id), "Unknown member"); }

    @Override
    public @Nullable BlockPos translate(BlockPos source) {
        if (!PlotNbtRemapper.DEFAULT.isPlotBlockPos(source.getX(), source.getY(), source.getZ())) return null;
        int x = (source.getX() - PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK) / PlotDelta.PLOT_BLOCK_SPAN;
        int z = (source.getZ() - PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK) / PlotDelta.PLOT_BLOCK_SPAN;
        PlotDelta delta = deltaForPlot(x, z);
        return delta == null ? null : delta.translate(source);
    }

    @Override public @Nullable PlotDelta deltaForPlot(int x, int z) {
        return plots.get(key(x, z));
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffff_ffffL);
    }
}

package com.moepus.sablebettertps.api.migration.spi;

import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Transaction-scoped integration for graphs spanning multiple plots. Invoked on the server
 * thread for pack/unpack and cross-dimension moves, not for in-place pose changes.
 */
public interface StructureGroupContributor {
    String modId();

    /**
     * Called once with the complete, root-first component. Write durable state to data without
     * modifying the world. Return an external endpoint to veto the move, otherwise null.
     */
    default @Nullable BlockPos capture(Source source, CompoundTag data) {
        return null;
    }

    /** Create fresh staging state for this operation. Data is empty if capture wrote nothing. */
    Placement begin(Target target, CompoundTag data);

    interface Source {
        ServerLevel level();

        List<ServerSubLevel> members();

        /** True for plot positions in this component, including non-BE cable endpoints. */
        boolean contains(BlockPos pos);

        /** Read-only, already serialized tags. Do not retain tags beyond capture. */
        Stream<CompoundTag> blockEntities();
    }

    interface Target {
        ServerLevel level();

        boolean unpacking();

        /** Plot translation for this member, including any vertical section shift. */
        PlotDelta delta(UUID member);

        /** Map a source plot coordinate exactly once; null denotes an external position. */
        @Nullable BlockPos translate(BlockPos source);
    }

    interface Placement {
        /** Original is read-only. Translated has already had standard NBT coordinates remapped. */
        default void remapBlockEntity(UUID owner, CompoundTag original, CompoundTag translated) {}

        /** All plots, poses, block entities and residents exist. Throw to abort staging. */
        void afterStaging(List<ServerSubLevel> members);

        /** Undo external side effects in reverse contributor order, before plots are removed. */
        default void rollback() {}

        /** Post-commit notifications only (such as replaying signals). Not a rollback point. */
        default void afterCommit() {}
    }
}

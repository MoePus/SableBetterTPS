package com.moepus.sablebettertps.api.migration.spi;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Early-stopping visitor for block entities within a migrating sub-level.
 *
 * <p>Callbacks must not add or remove block entities on the visited chunk while iterating.
 */
@FunctionalInterface
public interface BlockEntityVisitor<T extends BlockEntity> {
    /**
     * Visits a single block entity.
     *
     * @param pos         plot-space block position
     * @param blockEntity block entity instance at {@code pos}
     * @return {@code true} to continue visiting remaining block entities, {@code false} to stop
     */
    boolean visit(BlockPos pos, T blockEntity);
}

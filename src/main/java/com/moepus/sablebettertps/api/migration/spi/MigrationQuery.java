package com.moepus.sablebettertps.api.migration.spi;

import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;

/**
 * Allocation-free read-only view over a source sub-level during connectivity discovery, capture, and
 * source teardown.
 *
 * <p>Instances may be pooled and scoped to a single callback; callers must not retain references
 * beyond the enclosing SPI method invocation.
 */
public interface MigrationQuery {
    /**
     * Returns the dimension currently hosting the queried sub-level.
     */
    ServerLevel sourceLevel();

    /**
     * Returns the queried sub-level instance.
     */
    ServerSubLevel subLevel();

    /**
     * Returns the stable UUID of the queried sub-level.
     */
    UUID subLevelId();

    /**
     * Returns the zero-based plot X index of this sub-level within its container ({@code 0..127}
     * for the default plot grid).
     */
    int relativePlotX();

    /**
     * Returns the zero-based plot Z index of this sub-level within its container ({@code 0..127}
     * for the default plot grid).
     */
    int relativePlotZ();

    /**
     * Returns {@code true} if the sub-level may contain at least one block entity of {@code type}.
     */
    boolean mayContainBlockEntity(BlockEntityType<?> type);

    /**
     * Returns {@code true} if any non-empty section palette in the sub-level may contain {@code block}.
     */
    boolean mayContainBlock(Block block);

    /**
     * Returns {@code true} if any non-empty section palette in the sub-level may contain a block in {@code tag}.
     */
    boolean mayContainBlockTag(TagKey<Block> tag);

    /**
     * Visits all loaded block entities of {@code type} in the sub-level without allocating intermediate
     * collections or iterators.
     */
    <T extends BlockEntity> void forEachBlockEntity(BlockEntityType<T> type, BlockEntityVisitor<T> visitor);
}

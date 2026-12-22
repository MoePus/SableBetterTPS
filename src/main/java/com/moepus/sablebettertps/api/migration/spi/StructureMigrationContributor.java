package com.moepus.sablebettertps.api.migration.spi;

import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

/**
 * SPI for external mods storing per-dimension state outside standard block entity, entity, or item
 * NBT (for example, {@code SavedData} graphs or external managers).
 *
 * <p>Migration is strictly move-only: sub-level and plot-resident entity UUIDs are preserved across
 * dimensions and archive cycles, and only plot coordinates shift by {@link PlotDelta}.
 */
public interface StructureMigrationContributor {
    /**
     * Unique mod identifier used as the key in captured archive/snapshot {@code modData}.
     */
    String modId();

    /**
     * Fast pre-check invoked on the source sub-level before capture. Returning {@code false} skips
     * {@link #capture} and {@link #beforeSourceRemove} for this sub-level.
     */
    boolean mayAffect(MigrationQuery query);

    /**
     * Captures external mod state for the source sub-level into {@code modDataOut}.
     *
     * @return {@code true} if state was written and should be persisted under {@link #modId()};
     *         {@code false} to omit the key and skip {@link #restore} on the target
     */
    boolean capture(MigrationQuery query, CompoundTag modDataOut);

    /**
     * Invoked during commit immediately before the source sub-level is removed from its source
     * dimension, allowing the contributor to clean up source-side external registries.
     */
    default void beforeSourceRemove(MigrationQuery query) {}

    /**
     * Restores previously captured state onto {@code targetSubLevel} in {@code targetLevel}.
     * Invoked only when {@code modData} contains a payload recorded under {@link #modId()}.
     */
    void restore(
            ServerLevel targetLevel,
            ServerSubLevel targetSubLevel,
            PlotDelta delta,
            CompoundTag modData
    );

    /**
     * Optional hook to translate plot-space references inside an {@link ItemStack} carried by a
     * migrating block entity or entity inventory.
     *
     * @return {@code true} if {@code stack} was modified and callers should mark its container dirty
     */
    default boolean remapItemStack(ItemStack stack, PlotDelta delta) {
        return false;
    }
}

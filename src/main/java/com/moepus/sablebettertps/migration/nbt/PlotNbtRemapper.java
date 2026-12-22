package com.moepus.sablebettertps.migration.nbt;

import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemContainerContents;
import org.jetbrains.annotations.Nullable;

/**
 * Conservative NBT coordinate translator for Sable plot-space coordinates in
 * {@code [20_480_000, 20_742_144)}.
 *
 * <p>Supported representations:
 * <ul>
 *   <li>{@code int[3]} block positions ({@link IntArrayTag})</li>
 *   <li>{@code {X, Y, Z}} and {@code {x, y, z}} integer coordinate triples on a {@link CompoundTag}</li>
 *   <li>{@code {TileX, TileY, TileZ}} integer coordinates used by {@code HangingEntity}</li>
 *   <li>Packed {@code long} ({@link LongTag}) and {@code long[]} ({@link LongArrayTag}) block
 *       positions ({@link BlockPos#asLong}), skipping identifier/seed/time keys</li>
 *   <li>Plot-range {@code double} coordinates on resident entities (such as {@code Pos},
 *       {@code SuperGlueEntity} bounds, and {@code {x, y, z}}/{@code {X, Y, Z}} double triples),
 *       strictly requiring both horizontal components to lie inside the plot interval so ordinary
 *       local {@code double[3]} vectors are never modified</li>
 *   <li>Nested {@link ItemStack} {@code CUSTOM_DATA} and container components</li>
 * </ul>
 *
 * <p>When migrating a connected multi-sub-level group, supply a {@link PlotLookup} so each
 * plot-space coordinate is resolved by its source {@code (relativePlotX, relativePlotZ)} and
 * translated by that sub-level's own {@link PlotDelta}, leaving references to unrelated plots
 * untouched.
 */
public final class PlotNbtRemapper {
    public static final int DEFAULT_PLOT_MIN_BLOCK = 20_480_000;
    public static final int DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE = 20_742_144;
    public static final int MIN_VALID_Y = -2048;
    public static final int MAX_VALID_Y_EXCLUSIVE = 2048;
    private static final int PLOT_BLOCK_SHIFT = 11; // 2048 == 1 << 11

    public static final PlotNbtRemapper DEFAULT = new PlotNbtRemapper(
            DEFAULT_PLOT_MIN_BLOCK,
            DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE,
            DEFAULT_PLOT_MIN_BLOCK,
            DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE
    );

    /**
     * Resolves the {@link PlotDelta} applicable to a source relative plot index.
     * Returning {@code null} or {@link PlotDelta#ZERO} leaves coordinates in that plot unchanged.
     */
    @FunctionalInterface
    public interface PlotLookup {
        @Nullable PlotDelta deltaForPlot(int relativePlotX, int relativePlotZ);
    }

    private final int plotMinX;
    private final int plotMaxXExclusive;
    private final int plotMinZ;
    private final int plotMaxZExclusive;

    public PlotNbtRemapper(int plotMinX, int plotMaxXExclusive, int plotMinZ, int plotMaxZExclusive) {
        if (plotMinX >= plotMaxXExclusive) {
            throw new IllegalArgumentException("plotMinX must be < plotMaxXExclusive");
        }
        if (plotMinZ >= plotMaxZExclusive) {
            throw new IllegalArgumentException("plotMinZ must be < plotMaxZExclusive");
        }
        this.plotMinX = plotMinX;
        this.plotMaxXExclusive = plotMaxXExclusive;
        this.plotMinZ = plotMinZ;
        this.plotMaxZExclusive = plotMaxZExclusive;
    }

    public static boolean remap(CompoundTag tag, PlotDelta delta) {
        return DEFAULT.remapCompoundTag(tag, delta);
    }

    public static boolean remap(CompoundTag tag, PlotLookup lookup) {
        return DEFAULT.remapCompoundTag(tag, lookup);
    }

    public static boolean remap(ItemStack stack, PlotLookup lookup) {
        return DEFAULT.remapItemStack(stack, lookup);
    }

    public boolean isPlotBlockPos(int x, int y, int z) {
        return x >= plotMinX && x < plotMaxXExclusive
                && z >= plotMinZ && z < plotMaxZExclusive
                && y >= MIN_VALID_Y && y < MAX_VALID_Y_EXCLUSIVE;
    }

    public boolean isPlotDoublePos(double x, double y, double z) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && x >= plotMinX && x < plotMaxXExclusive
                && z >= plotMinZ && z < plotMaxZExclusive
                && y >= MIN_VALID_Y && y < MAX_VALID_Y_EXCLUSIVE;
    }

    /**
     * Remaps all matching plot-space coordinates in {@code tag} in place using a single delta.
     *
     * @return {@code true} if at least one coordinate value was modified
     */
    public boolean remapCompoundTag(CompoundTag tag, PlotDelta delta) {
        Objects.requireNonNull(tag, "tag");
        Objects.requireNonNull(delta, "delta");
        if (delta.isZero()) {
            return false;
        }
        return remapCompoundInternal(tag, (relPlotX, relPlotZ) -> delta);
    }

    /**
     * Remaps plot-space coordinates in {@code tag} in place by resolving each coordinate's source
     * relative plot through {@code lookup}.
     *
     * @return {@code true} if at least one coordinate value was modified
     */
    public boolean remapCompoundTag(CompoundTag tag, PlotLookup lookup) {
        Objects.requireNonNull(tag, "tag");
        Objects.requireNonNull(lookup, "lookup");
        return remapCompoundInternal(tag, lookup);
    }

    /**
     * Remaps plot-space coordinates inside an {@link ItemStack}'s {@code CUSTOM_DATA} and nested
     * container contents by resolving each coordinate's source relative plot through {@code lookup}.
     *
     * @return {@code true} if any component on {@code stack} was modified
     */
    public boolean remapItemStack(ItemStack stack, PlotLookup lookup) {
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(lookup, "lookup");
        if (stack.isEmpty()) {
            return false;
        }
        return remapItemStackInternal(stack, lookup);
    }

    private boolean remapItemStackInternal(ItemStack stack, PlotLookup lookup) {
        boolean modified = false;

        CustomData customData = stack.get(DataComponents.CUSTOM_DATA);
        if (customData != null && !customData.isEmpty()) {
            CompoundTag copy = customData.copyTag();
            if (remapCompoundInternal(copy, lookup)) {
                stack.set(DataComponents.CUSTOM_DATA, CustomData.of(copy));
                modified = true;
            }
        }

        CustomData blockEntityData = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        if (blockEntityData != null && !blockEntityData.isEmpty()) {
            CompoundTag copy = blockEntityData.copyTag();
            if (remapCompoundInternal(copy, lookup)) {
                stack.set(DataComponents.BLOCK_ENTITY_DATA, CustomData.of(copy));
                modified = true;
            }
        }

        ItemContainerContents container = stack.get(DataComponents.CONTAINER);
        if (container != null) {
            int slots = container.getSlots();
            if (slots > 0) {
                boolean containerModified = false;
                List<ItemStack> updated = new ArrayList<>(slots);
                for (int i = 0; i < slots; i++) {
                    ItemStack nested = container.getStackInSlot(i);
                    if (!nested.isEmpty() && remapItemStackInternal(nested, lookup)) {
                        containerModified = true;
                    }
                    updated.add(nested);
                }
                if (containerModified) {
                    stack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(updated));
                    modified = true;
                }
            }
        }

        BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
        if (bundle != null && !bundle.isEmpty()) {
            boolean bundleModified = false;
            List<ItemStack> updated = new ArrayList<>(bundle.size());
            for (ItemStack nested : bundle.itemsCopy()) {
                if (!nested.isEmpty() && remapItemStackInternal(nested, lookup)) {
                    bundleModified = true;
                }
                updated.add(nested);
            }
            if (bundleModified) {
                stack.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(updated));
                modified = true;
            }
        }

        return modified;
    }

    private @Nullable PlotDelta resolveDelta(int x, int y, int z, PlotLookup lookup) {
        if (!isPlotBlockPos(x, y, z)) {
            return null;
        }
        int relPlotX = (x - plotMinX) >> PLOT_BLOCK_SHIFT;
        int relPlotZ = (z - plotMinZ) >> PLOT_BLOCK_SHIFT;
        PlotDelta delta = lookup.deltaForPlot(relPlotX, relPlotZ);
        return (delta == null || delta.isZero()) ? null : delta;
    }

    private @Nullable PlotDelta resolveDelta(double x, double y, double z, PlotLookup lookup) {
        if (!isPlotDoublePos(x, y, z)) {
            return null;
        }
        int relPlotX = ((int) Math.floor(x) - plotMinX) >> PLOT_BLOCK_SHIFT;
        int relPlotZ = ((int) Math.floor(z) - plotMinZ) >> PLOT_BLOCK_SHIFT;
        PlotDelta delta = lookup.deltaForPlot(relPlotX, relPlotZ);
        return (delta == null || delta.isZero()) ? null : delta;
    }

    private boolean remapCompoundInternal(CompoundTag tag, PlotLookup lookup) {
        boolean modified = false;

        // Integer coordinate triples on the compound itself
        modified |= remapIntTriple(tag, "X", "Y", "Z", lookup);
        modified |= remapIntTriple(tag, "x", "y", "z", lookup);
        modified |= remapIntTriple(tag, "TileX", "TileY", "TileZ", lookup);

        // Plot-range double coordinate triples / AABBs on resident entities (e.g. SuperGlueEntity)
        modified |= remapDoubleTriple(tag, "X", "Y", "Z", lookup);
        modified |= remapDoubleTriple(tag, "x", "y", "z", lookup);
        modified |= remapDoubleBox(tag, "minX", "minY", "minZ", "maxX", "maxY", "maxZ", lookup);
        modified |= remapDoubleBox(tag, "MinX", "MinY", "MinZ", "MaxX", "MaxY", "MaxZ", lookup);

        for (String key : tag.getAllKeys()) {
            Tag child = tag.get(key);
            if (child == null) {
                continue;
            }
            byte type = child.getId();
            if (type == Tag.TAG_COMPOUND) {
                modified |= remapCompoundInternal((CompoundTag) child, lookup);
            } else if (type == Tag.TAG_LIST) {
                modified |= remapListInternal((ListTag) child, key, lookup);
            } else if (type == Tag.TAG_INT_ARRAY) {
                modified |= remapIntArray((IntArrayTag) child, lookup);
            } else if (type == Tag.TAG_LONG) {
                if (!isExcludedLongKey(key)) {
                    long packed = ((LongTag) child).getAsLong();
                    long remapped = tryRemapPackedPos(packed, lookup);
                    if (remapped != packed) {
                        tag.putLong(key, remapped);
                        modified = true;
                    }
                }
            } else if (type == Tag.TAG_LONG_ARRAY) {
                if (!isExcludedLongKey(key)) {
                    modified |= remapLongArray((LongArrayTag) child, lookup);
                }
            }
        }
        return modified;
    }

    private boolean remapListInternal(ListTag list, String parentKey, PlotLookup lookup) {
        if (list.isEmpty()) {
            return false;
        }
        byte elemType = list.getElementType();
        boolean modified = false;
        if (elemType == Tag.TAG_COMPOUND) {
            for (int i = 0; i < list.size(); i++) {
                modified |= remapCompoundInternal(list.getCompound(i), lookup);
            }
        } else if (elemType == Tag.TAG_LIST) {
            for (int i = 0; i < list.size(); i++) {
                modified |= remapListInternal(list.getList(i), parentKey, lookup);
            }
        } else if (elemType == Tag.TAG_INT_ARRAY) {
            for (int i = 0; i < list.size(); i++) {
                Tag element = list.get(i);
                if (element instanceof IntArrayTag arr) {
                    modified |= remapIntArray(arr, lookup);
                }
            }
        } else if (elemType == Tag.TAG_LONG) {
            if (!isExcludedLongKey(parentKey)) {
                for (int i = 0; i < list.size(); i++) {
                    Tag element = list.get(i);
                    if (element instanceof LongTag longTag) {
                        long packed = longTag.getAsLong();
                        long remapped = tryRemapPackedPos(packed, lookup);
                        if (remapped != packed) {
                            list.set(i, LongTag.valueOf(remapped));
                            modified = true;
                        }
                    }
                }
            }
        } else if (elemType == Tag.TAG_LONG_ARRAY) {
            if (!isExcludedLongKey(parentKey)) {
                for (int i = 0; i < list.size(); i++) {
                    Tag element = list.get(i);
                    if (element instanceof LongArrayTag arr) {
                        modified |= remapLongArray(arr, lookup);
                    }
                }
            }
        } else if (elemType == Tag.TAG_DOUBLE) {
            if (!isExcludedDoubleVectorKey(parentKey)) {
                int size = list.size();
                if (size == 3) {
                    double x = list.getDouble(0);
                    double y = list.getDouble(1);
                    double z = list.getDouble(2);
                    PlotDelta delta = resolveDelta(x, y, z, lookup);
                    if (delta != null) {
                        list.set(0, DoubleTag.valueOf(x + delta.deltaBlockX()));
                        list.set(1, DoubleTag.valueOf(y + delta.deltaBlockY()));
                        list.set(2, DoubleTag.valueOf(z + delta.deltaBlockZ()));
                        modified = true;
                    }
                } else if (size == 6) {
                    double x0 = list.getDouble(0);
                    double y0 = list.getDouble(1);
                    double z0 = list.getDouble(2);
                    double x1 = list.getDouble(3);
                    double y1 = list.getDouble(4);
                    double z1 = list.getDouble(5);
                    PlotDelta d0 = resolveDelta(x0, y0, z0, lookup);
                    PlotDelta d1 = resolveDelta(x1, y1, z1, lookup);
                    if (d0 != null && d0.equals(d1)) {
                        int dx = d0.deltaBlockX();
                        int dy = d0.deltaBlockY();
                        int dz = d0.deltaBlockZ();
                        list.set(0, DoubleTag.valueOf(x0 + dx));
                        list.set(1, DoubleTag.valueOf(y0 + dy));
                        list.set(2, DoubleTag.valueOf(z0 + dz));
                        list.set(3, DoubleTag.valueOf(x1 + dx));
                        list.set(4, DoubleTag.valueOf(y1 + dy));
                        list.set(5, DoubleTag.valueOf(z1 + dz));
                        modified = true;
                    }
                }
            }
        }
        return modified;
    }

    private boolean remapIntTriple(
            CompoundTag tag,
            String keyX,
            String keyY,
            String keyZ,
            PlotLookup lookup
    ) {
        if (!tag.contains(keyX, Tag.TAG_INT)
                || !tag.contains(keyY, Tag.TAG_INT)
                || !tag.contains(keyZ, Tag.TAG_INT)) {
            return false;
        }
        int x = tag.getInt(keyX);
        int y = tag.getInt(keyY);
        int z = tag.getInt(keyZ);
        PlotDelta delta = resolveDelta(x, y, z, lookup);
        if (delta == null) {
            return false;
        }
        tag.putInt(keyX, x + delta.deltaBlockX());
        tag.putInt(keyY, y + delta.deltaBlockY());
        tag.putInt(keyZ, z + delta.deltaBlockZ());
        return true;
    }

    private boolean remapDoubleTriple(
            CompoundTag tag,
            String keyX,
            String keyY,
            String keyZ,
            PlotLookup lookup
    ) {
        if (!tag.contains(keyX, Tag.TAG_DOUBLE)
                || !tag.contains(keyY, Tag.TAG_DOUBLE)
                || !tag.contains(keyZ, Tag.TAG_DOUBLE)) {
            return false;
        }
        double x = tag.getDouble(keyX);
        double y = tag.getDouble(keyY);
        double z = tag.getDouble(keyZ);
        PlotDelta delta = resolveDelta(x, y, z, lookup);
        if (delta == null) {
            return false;
        }
        tag.putDouble(keyX, x + delta.deltaBlockX());
        tag.putDouble(keyY, y + delta.deltaBlockY());
        tag.putDouble(keyZ, z + delta.deltaBlockZ());
        return true;
    }

    private boolean remapDoubleBox(
            CompoundTag tag,
            String minXKey,
            String minYKey,
            String minZKey,
            String maxXKey,
            String maxYKey,
            String maxZKey,
            PlotLookup lookup
    ) {
        if (!tag.contains(minXKey, Tag.TAG_DOUBLE)
                || !tag.contains(minYKey, Tag.TAG_DOUBLE)
                || !tag.contains(minZKey, Tag.TAG_DOUBLE)
                || !tag.contains(maxXKey, Tag.TAG_DOUBLE)
                || !tag.contains(maxYKey, Tag.TAG_DOUBLE)
                || !tag.contains(maxZKey, Tag.TAG_DOUBLE)) {
            return false;
        }
        double minX = tag.getDouble(minXKey);
        double minY = tag.getDouble(minYKey);
        double minZ = tag.getDouble(minZKey);
        double maxX = tag.getDouble(maxXKey);
        double maxY = tag.getDouble(maxYKey);
        double maxZ = tag.getDouble(maxZKey);
        PlotDelta dMin = resolveDelta(minX, minY, minZ, lookup);
        PlotDelta dMax = resolveDelta(maxX, maxY, maxZ, lookup);
        if (dMin == null || !dMin.equals(dMax)) {
            return false;
        }
        int dx = dMin.deltaBlockX();
        int dy = dMin.deltaBlockY();
        int dz = dMin.deltaBlockZ();
        tag.putDouble(minXKey, minX + dx);
        tag.putDouble(minYKey, minY + dy);
        tag.putDouble(minZKey, minZ + dz);
        tag.putDouble(maxXKey, maxX + dx);
        tag.putDouble(maxYKey, maxY + dy);
        tag.putDouble(maxZKey, maxZ + dz);
        return true;
    }

    private boolean remapIntArray(IntArrayTag tag, PlotLookup lookup) {
        int[] values = tag.getAsIntArray();
        if (values.length != 3) {
            return false;
        }
        int x = values[0];
        int y = values[1];
        int z = values[2];
        PlotDelta delta = resolveDelta(x, y, z, lookup);
        if (delta == null) {
            return false;
        }
        values[0] = x + delta.deltaBlockX();
        values[1] = y + delta.deltaBlockY();
        values[2] = z + delta.deltaBlockZ();
        return true;
    }

    private boolean remapLongArray(LongArrayTag tag, PlotLookup lookup) {
        long[] values = tag.getAsLongArray();
        boolean modified = false;
        for (int i = 0; i < values.length; i++) {
            long packed = values[i];
            long remapped = tryRemapPackedPos(packed, lookup);
            if (remapped != packed) {
                values[i] = remapped;
                modified = true;
            }
        }
        return modified;
    }

    private long tryRemapPackedPos(long packed, PlotLookup lookup) {
        int x = BlockPos.getX(packed);
        int y = BlockPos.getY(packed);
        int z = BlockPos.getZ(packed);
        PlotDelta delta = resolveDelta(x, y, z, lookup);
        if (delta == null) {
            return packed;
        }
        return BlockPos.asLong(
                x + delta.deltaBlockX(),
                y + delta.deltaBlockY(),
                z + delta.deltaBlockZ()
        );
    }

    static boolean isExcludedLongKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("uuid")
                || lower.contains("seed")
                || lower.contains("time")
                || lower.contains("tick")
                || lower.contains("hash")
                || lower.contains("checksum")
                || lower.contains("most")
                || lower.contains("least")
                || lower.equals("m")
                || lower.equals("l")
                || lower.equals("version")
                || lower.equals("energy")
                || lower.equals("amount");
    }

    static boolean isExcludedDoubleVectorKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.equals("motion")
                || lower.equals("rotation")
                || lower.contains("velocity")
                || lower.equals("normal")
                || lower.equals("direction")
                || lower.equals("scale")
                || lower.equals("size")
                || lower.equals("extent");
    }
}

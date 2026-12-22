package com.moepus.sablebettertps.api.migration.spi;

import net.minecraft.core.BlockPos;

/**
 * Chunk- and section-aligned integer plot translation between a source plot origin and a destination
 * plot origin:
 * <pre>
 *   deltaBlockX = 2048 * deltaPlotX
 *   deltaBlockY =   16 * deltaSectionY
 *   deltaBlockZ = 2048 * deltaPlotZ
 * </pre>
 */
public record PlotDelta(int deltaPlotX, int deltaSectionY, int deltaPlotZ) {
    public static final int PLOT_CHUNK_SPAN = 128;
    public static final int PLOT_BLOCK_SPAN = 2048;
    public static final int SECTION_BLOCK_HEIGHT = 16;

    public static final PlotDelta ZERO = new PlotDelta(0, 0, 0);

    public int deltaChunkX() {
        return Math.multiplyExact(deltaPlotX, PLOT_CHUNK_SPAN);
    }

    public int deltaChunkZ() {
        return Math.multiplyExact(deltaPlotZ, PLOT_CHUNK_SPAN);
    }

    public int deltaBlockX() {
        return Math.multiplyExact(deltaPlotX, PLOT_BLOCK_SPAN);
    }

    public int deltaBlockY() {
        return Math.multiplyExact(deltaSectionY, SECTION_BLOCK_HEIGHT);
    }

    public int deltaBlockZ() {
        return Math.multiplyExact(deltaPlotZ, PLOT_BLOCK_SPAN);
    }

    public boolean isZero() {
        return deltaPlotX == 0 && deltaSectionY == 0 && deltaPlotZ == 0;
    }

    public BlockPos translate(BlockPos pos) {
        if (isZero()) {
            return pos;
        }
        return pos.offset(deltaBlockX(), deltaBlockY(), deltaBlockZ());
    }

    public long translatePackedBlockPos(long packedPos) {
        if (isZero()) {
            return packedPos;
        }
        int x = BlockPos.getX(packedPos) + deltaBlockX();
        int y = BlockPos.getY(packedPos) + deltaBlockY();
        int z = BlockPos.getZ(packedPos) + deltaBlockZ();
        return BlockPos.asLong(x, y, z);
    }

    public PlotDelta negate() {
        return isZero() ? ZERO : new PlotDelta(-deltaPlotX, -deltaSectionY, -deltaPlotZ);
    }
}

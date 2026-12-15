package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Lightweight directory snapshot describing a live or unloaded sub-level in a dimension.
 */
public record StructureSummary(
        UUID subLevelId,
        ResourceKey<Level> dimension,
        double posX,
        double posY,
        double posZ,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        @Nullable String displayName,
        int blockCount,
        boolean loaded,
        int connectedCount
) {
    public StructureSummary {
        Objects.requireNonNull(subLevelId, "subLevelId");
        Objects.requireNonNull(dimension, "dimension");
        if (blockCount < 0) {
            throw new IllegalArgumentException("blockCount must be non-negative");
        }
        if (connectedCount < 0) {
            throw new IllegalArgumentException("connectedCount must be non-negative");
        }
    }
}

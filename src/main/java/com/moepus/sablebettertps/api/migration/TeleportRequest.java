package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/**
 * Request to move a live sub-level (and optionally its rigid connected component and accompanying
 * world entities) to a target world pose within the same or another dimension.
 *
 * <p>Teleportation fails with {@link MigrationStatus#TELEPORT_FORBIDDEN_BLOCK} if any sub-level in
 * the component contains a block in {@link SableStructureTags#CANNOT_TELEPORT}.
 */
public record TeleportRequest(
        ResourceKey<Level> sourceDimension,
        UUID subLevelId,
        ResourceKey<Level> targetDimension,
        Vector3dc targetPosition,
        @Nullable Quaterniondc targetOrientation,
        boolean includeConnected,
        boolean includeWorldEntities,
        TetherPolicy tetherPolicy
) {
    public TeleportRequest {
        Objects.requireNonNull(sourceDimension, "sourceDimension");
        Objects.requireNonNull(subLevelId, "subLevelId");
        Objects.requireNonNull(targetDimension, "targetDimension");
        Objects.requireNonNull(targetPosition, "targetPosition");
        Objects.requireNonNull(tetherPolicy, "tetherPolicy");
        if (!targetPosition.isFinite()) {
            throw new IllegalArgumentException("targetPosition must be finite");
        }
        targetPosition = new Vector3d(targetPosition);
        if (targetOrientation != null) {
            double lenSq = targetOrientation.lengthSquared();
            if (!Double.isFinite(lenSq) || lenSq == 0.0) {
                throw new IllegalArgumentException("targetOrientation must be finite and non-zero");
            }
            targetOrientation = new Quaterniond(targetOrientation).normalize();
        }
    }

    public TeleportRequest(
            ResourceKey<Level> sourceDimension,
            UUID subLevelId,
            ResourceKey<Level> targetDimension,
            Vector3dc targetPosition
    ) {
        this(
                sourceDimension,
                subLevelId,
                targetDimension,
                targetPosition,
                null,
                true,
                true,
                TetherPolicy.FAIL_ON_EXTERNAL
        );
    }

    public static TeleportRequest of(
            ResourceKey<Level> sourceDimension,
            UUID subLevelId,
            ResourceKey<Level> targetDimension,
            Vector3dc targetPosition
    ) {
        return new TeleportRequest(sourceDimension, subLevelId, targetDimension, targetPosition);
    }

    public TeleportRequest withOrientation(@Nullable Quaterniondc targetOrientation) {
        return new TeleportRequest(
                sourceDimension,
                subLevelId,
                targetDimension,
                targetPosition,
                targetOrientation,
                includeConnected,
                includeWorldEntities,
                tetherPolicy
        );
    }

    public TeleportRequest withIncludeConnected(boolean includeConnected) {
        return new TeleportRequest(
                sourceDimension,
                subLevelId,
                targetDimension,
                targetPosition,
                targetOrientation,
                includeConnected,
                includeWorldEntities,
                tetherPolicy
        );
    }

    public TeleportRequest withIncludeWorldEntities(boolean includeWorldEntities) {
        return new TeleportRequest(
                sourceDimension,
                subLevelId,
                targetDimension,
                targetPosition,
                targetOrientation,
                includeConnected,
                includeWorldEntities,
                tetherPolicy
        );
    }

    public TeleportRequest withTetherPolicy(TetherPolicy tetherPolicy) {
        return new TeleportRequest(
                sourceDimension,
                subLevelId,
                targetDimension,
                targetPosition,
                targetOrientation,
                includeConnected,
                includeWorldEntities,
                tetherPolicy
        );
    }
}

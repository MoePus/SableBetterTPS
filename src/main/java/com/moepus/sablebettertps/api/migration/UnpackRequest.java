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
 * Request to consume a vaulted archive and materialize its sub-levels at a target world pose.
 */
public record UnpackRequest(
        UUID archiveId,
        ResourceKey<Level> targetDimension,
        Vector3dc targetPosition,
        @Nullable Quaterniondc targetOrientation
) {
    public UnpackRequest {
        Objects.requireNonNull(archiveId, "archiveId");
        Objects.requireNonNull(targetDimension, "targetDimension");
        Objects.requireNonNull(targetPosition, "targetPosition");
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

    public UnpackRequest(
            UUID archiveId,
            ResourceKey<Level> targetDimension,
            Vector3dc targetPosition
    ) {
        this(archiveId, targetDimension, targetPosition, null);
    }

    public static UnpackRequest of(
            UUID archiveId,
            ResourceKey<Level> targetDimension,
            Vector3dc targetPosition
    ) {
        return new UnpackRequest(archiveId, targetDimension, targetPosition);
    }

    public UnpackRequest withOrientation(@Nullable Quaterniondc targetOrientation) {
        return new UnpackRequest(archiveId, targetDimension, targetPosition, targetOrientation);
    }
}

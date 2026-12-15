package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

/**
 * Immutable result of an asynchronous structure migration, pack, unpack, or delete operation.
 */
public record MigrationResult(
        MigrationStatus status,
        @Nullable String message,
        @Nullable UUID primarySubLevelId,
        @Nullable UUID archiveId,
        int affectedSubLevelCount,
        int movedEntityCount,
        @Nullable BlockPos blockingPos
) {
    public MigrationResult {
        Objects.requireNonNull(status, "status");
        if (affectedSubLevelCount < 0) {
            throw new IllegalArgumentException("affectedSubLevelCount must be non-negative");
        }
        if (movedEntityCount < 0) {
            throw new IllegalArgumentException("movedEntityCount must be non-negative");
        }
    }

    public boolean isSuccess() {
        return status.isSuccess();
    }

    public static MigrationResult success(
            @Nullable UUID primarySubLevelId,
            @Nullable UUID archiveId,
            int affectedSubLevelCount,
            int movedEntityCount
    ) {
        return new MigrationResult(
                MigrationStatus.SUCCESS,
                null,
                primarySubLevelId,
                archiveId,
                affectedSubLevelCount,
                movedEntityCount,
                null
        );
    }

    public static MigrationResult failure(MigrationStatus status, @Nullable String message) {
        return failure(status, message, null, null);
    }

    public static MigrationResult failure(
            MigrationStatus status,
            @Nullable String message,
            @Nullable UUID primarySubLevelId,
            @Nullable BlockPos blockingPos
    ) {
        if (status == MigrationStatus.SUCCESS) {
            throw new IllegalArgumentException("Failure result cannot have SUCCESS status");
        }
        return new MigrationResult(status, message, primarySubLevelId, null, 0, 0, blockingPos);
    }
}

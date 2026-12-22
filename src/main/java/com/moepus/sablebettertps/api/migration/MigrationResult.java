package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

/**
 * Immutable result of an asynchronous structure migration, pack, unpack, or delete operation.
 *
 * @param status                terminal outcome code
 * @param message               optional human-readable detail on failure
 * @param primarySubLevelId     root sub-level UUID involved in the operation, if known
 * @param archiveId             vault archive UUID produced by {@code pack}, or {@code null} otherwise
 * @param affectedSubLevelCount number of sub-levels moved, packed, unpacked, or deleted on success
 * @param movedEntityCount      number of accompanying world entities moved by {@code teleport}
 * @param blockingPos           block position responsible for a preflight block (such as
 *                              {@link MigrationStatus#RIGID_WORLD_ANCHOR},
 *                              {@link MigrationStatus#EXTERNAL_TETHER_BLOCKED},
 *                              {@link MigrationStatus#PACK_FORBIDDEN_BLOCK}, or
 *                              {@link MigrationStatus#TELEPORT_FORBIDDEN_BLOCK}), if applicable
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

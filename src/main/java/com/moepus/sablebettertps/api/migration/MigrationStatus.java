package com.moepus.sablebettertps.api.migration;

/**
 * Terminal outcome code for a structure migration, pack, unpack, or delete operation.
 */
public enum MigrationStatus {
    SUCCESS,
    INVALID_REQUEST,
    NOT_FOUND,
    ALREADY_IN_FLIGHT,
    HEIGHT_EXCEEDED,
    NO_FREE_PLOT,
    OUT_OF_WORLD_BORDER,
    RIGID_WORLD_ANCHOR,
    EXTERNAL_TETHER_BLOCKED,
    PACK_FORBIDDEN_BLOCK,
    TELEPORT_FORBIDDEN_BLOCK,
    DUPLICATE_LIVE_UUID,
    ARCHIVE_NOT_FOUND,
    ARCHIVE_CORRUPTED,
    PREFLIGHT_FAILED,
    STAGE_FAILED,
    INTERNAL_ERROR;

    public boolean isSuccess() {
        return this == SUCCESS;
    }
}

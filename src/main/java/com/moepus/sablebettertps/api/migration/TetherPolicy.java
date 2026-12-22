package com.moepus.sablebettertps.api.migration;

/**
 * Policy governing {@link com.moepus.sablebettertps.api.migration.spi.EdgeKind#DETACHABLE_TETHER}
 * edges that cross outside the migrating connected component (including tethers anchored to world
 * terrain).
 */
public enum TetherPolicy {
    /**
     * Abort the migration during preflight if any detachable tether connects outside the component.
     */
    FAIL_ON_EXTERNAL,

    /**
     * Sever external detachable tethers via contributor hooks and continue the migration.
     */
    SEVER_EXTERNAL
}

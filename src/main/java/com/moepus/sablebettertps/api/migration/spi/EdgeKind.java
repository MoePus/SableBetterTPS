package com.moepus.sablebettertps.api.migration.spi;

import com.moepus.sablebettertps.api.migration.TetherPolicy;

/**
 * Classification of an explicit structural connection between a source sub-level and either
 * another sub-level or a world anchor.
 */
public enum EdgeKind {
    /**
     * Rigid mechanical coupling (bearings, hinges, welds, turntables) that must move together as a
     * single connected component. A rigid edge anchored to world terrain blocks migration.
     */
    RIGID_COMPONENT,

    /**
     * Detachable link (ropes, docking locks, springs). Moves intact when both endpoints belong to
     * the migrating component; handled according to {@link TetherPolicy} when crossing the boundary.
     */
    DETACHABLE_TETHER,

    /**
     * Logical or wireless link that does not expand the physical connected component.
     */
    SIGNAL_ONLY
}

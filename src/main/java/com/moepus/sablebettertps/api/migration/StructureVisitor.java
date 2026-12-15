package com.moepus.sablebettertps.api.migration;

/**
 * Early-stopping visitor over indexed structures in a dimension.
 */
@FunctionalInterface
public interface StructureVisitor {
    /**
     * Visits a single structure summary.
     *
     * @param summary snapshot of the indexed structure
     * @return {@code true} to continue visiting remaining structures, {@code false} to stop early
     */
    boolean visit(StructureSummary summary);
}

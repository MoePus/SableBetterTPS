package com.moepus.sablebettertps.api.migration.spi;

import java.util.UUID;

/**
 * Reusable callback sink populated during explicit connectivity discovery.
 *
 * <p>Implementations are scoped to a single {@link StructureConnectivityContributor#collectEdges}
 * invocation and must not be retained or invoked after the callback returns.
 */
public interface EdgeSink {
    /**
     * Records a directed connection from the queried source sub-level to another sub-level.
     *
     * @param targetId      UUID of the connected sub-level
     * @param kind          structural classification of the edge
     * @param anchorPosLong packed {@link net.minecraft.core.BlockPos#asLong()} on the source side
     */
    void acceptSubLevel(UUID targetId, EdgeKind kind, long anchorPosLong);

    /**
     * Records a connection from the queried source sub-level to a fixed world position.
     *
     * @param kind         structural classification of the edge
     * @param worldPosLong packed {@link net.minecraft.core.BlockPos#asLong()} in world coordinates
     */
    void acceptWorldAnchor(EdgeKind kind, long worldPosLong);
}

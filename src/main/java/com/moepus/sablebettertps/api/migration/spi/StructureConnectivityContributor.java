package com.moepus.sablebettertps.api.migration.spi;

import com.moepus.sablebettertps.api.migration.TetherPolicy;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * SPI for external mods to report explicit structural connections and sever detachable tethers.
 */
public interface StructureConnectivityContributor {
    /**
     * Stable mod identifier owning this contributor.
     */
    String modId();

    /**
     * Emits all explicit connections originating from {@code source} into the scoped {@code sink}.
     * Implementations must not retain {@code query} or {@code sink} after returning.
     */
    void collectEdges(ServerLevel level, ServerSubLevel source, MigrationQuery query, EdgeSink sink);

    /**
     * Statelessly severs a {@link EdgeKind#DETACHABLE_TETHER} edge previously emitted by this
     * contributor when {@link TetherPolicy#SEVER_EXTERNAL} is active.
     *
     * @param level            source dimension
     * @param source           source sub-level
     * @param targetSubLevelId target sub-level UUID, or {@code null} when severing a world anchor
     * @param anchorPosLong    packed block position originally passed to {@link EdgeSink}
     */
    default void severEdge(
            ServerLevel level,
            ServerSubLevel source,
            @Nullable UUID targetSubLevelId,
            long anchorPosLong
    ) {}
}

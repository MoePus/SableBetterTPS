package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Request to move a live sub-level (and optionally its rigid connected component) out of the world
 * into a single-use server vault archive.
 */
public record PackRequest(
        ResourceKey<Level> sourceDimension,
        UUID subLevelId,
        boolean includeConnected,
        TetherPolicy tetherPolicy,
        @Nullable String displayNameOverride
) {
    public PackRequest {
        Objects.requireNonNull(sourceDimension, "sourceDimension");
        Objects.requireNonNull(subLevelId, "subLevelId");
        Objects.requireNonNull(tetherPolicy, "tetherPolicy");
    }

    public PackRequest(ResourceKey<Level> sourceDimension, UUID subLevelId) {
        this(sourceDimension, subLevelId, true, TetherPolicy.FAIL_ON_EXTERNAL, null);
    }
}

package com.moepus.sablebettertps.api.migration;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Request to move a live sub-level (and optionally its rigid connected component) out of the world
 * into a single-use server vault archive.
 *
 * <p>Non-contraption passengers are dismounted when packing. Packing fails with
 * {@link MigrationStatus#PACK_FORBIDDEN_BLOCK} if any sub-level in the component contains a block
 * in {@link SableStructureTags#CANNOT_PACK}.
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

    public static PackRequest of(ResourceKey<Level> sourceDimension, UUID subLevelId) {
        return new PackRequest(sourceDimension, subLevelId);
    }

    public PackRequest withIncludeConnected(boolean includeConnected) {
        return new PackRequest(sourceDimension, subLevelId, includeConnected, tetherPolicy, displayNameOverride);
    }

    public PackRequest withTetherPolicy(TetherPolicy tetherPolicy) {
        return new PackRequest(sourceDimension, subLevelId, includeConnected, tetherPolicy, displayNameOverride);
    }

    public PackRequest withDisplayName(@Nullable String displayNameOverride) {
        return new PackRequest(sourceDimension, subLevelId, includeConnected, tetherPolicy, displayNameOverride);
    }
}

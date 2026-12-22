package com.moepus.sablebettertps.api.migration;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;

/**
 * Block tags governing structure packing and teleportation eligibility.
 */
public final class SableStructureTags {
    /**
     * Any physical structure (or connected sub-level in its component) containing a block in this
     * tag cannot be packed into a vault archive ({@link MigrationStatus#PACK_FORBIDDEN_BLOCK}).
     */
    public static final TagKey<Block> CANNOT_PACK = TagKey.create(
            Registries.BLOCK,
            ResourceLocation.fromNamespaceAndPath("sablebettertps", "cannot_pack")
    );

    /**
     * Any physical structure (or connected sub-level in its component) containing a block in this
     * tag cannot be teleported ({@link MigrationStatus#TELEPORT_FORBIDDEN_BLOCK}).
     */
    public static final TagKey<Block> CANNOT_TELEPORT = TagKey.create(
            Registries.BLOCK,
            ResourceLocation.fromNamespaceAndPath("sablebettertps", "cannot_teleport")
    );

    private SableStructureTags() {}
}

package com.moepus.sablebettertps.migration.vault;

import com.moepus.sablebettertps.api.migration.StructureSummary;
import com.moepus.sablebettertps.api.migration.StructureVisitor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

/**
 * Persistent lightweight directory of all live and unloaded sub-levels across dimensions.
 *
 * <p>Stored once on the overworld {@code DimensionDataStorage} so cross-dimension listings,
 * O(1) presence checks, and unpack duplicate-UUID guards never scan {@code .sable} storage files.
 */
public final class StructureDirectorySavedData extends SavedData {
    public static final String DATA_NAME = "sablebettertps_structure_directory";

    private static final int FORMAT_VERSION = 1;

    public record DirectoryEntry(
            UUID subLevelUuid,
            ResourceKey<Level> dimension,
            double posX,
            double posY,
            double posZ,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            @Nullable String displayName,
            int blockCount,
            boolean loaded,
            List<UUID> explicitConnectedUuids,
            StructureSummary summary
    ) {
        public DirectoryEntry(
                UUID subLevelUuid,
                ResourceKey<Level> dimension,
                double posX,
                double posY,
                double posZ,
                double minX,
                double minY,
                double minZ,
                double maxX,
                double maxY,
                double maxZ,
                @Nullable String displayName,
                int blockCount,
                boolean loaded,
                List<UUID> explicitConnectedUuids
        ) {
            this(
                    Objects.requireNonNull(subLevelUuid, "subLevelUuid"),
                    Objects.requireNonNull(dimension, "dimension"),
                    posX,
                    posY,
                    posZ,
                    minX,
                    minY,
                    minZ,
                    maxX,
                    maxY,
                    maxZ,
                    displayName,
                    blockCount,
                    loaded,
                    List.copyOf(Objects.requireNonNull(explicitConnectedUuids, "explicitConnectedUuids")),
                    new StructureSummary(
                            subLevelUuid,
                            dimension,
                            posX,
                            posY,
                            posZ,
                            minX,
                            minY,
                            minZ,
                            maxX,
                            maxY,
                            maxZ,
                            displayName,
                            blockCount,
                            loaded,
                            explicitConnectedUuids.size()
                    )
            );
        }

        public DirectoryEntry withLoaded(boolean nextLoaded) {
            if (this.loaded == nextLoaded) {
                return this;
            }
            return new DirectoryEntry(
                    subLevelUuid,
                    dimension,
                    posX,
                    posY,
                    posZ,
                    minX,
                    minY,
                    minZ,
                    maxX,
                    maxY,
                    maxZ,
                    displayName,
                    blockCount,
                    nextLoaded,
                    explicitConnectedUuids,
                    new StructureSummary(
                            subLevelUuid,
                            dimension,
                            posX,
                            posY,
                            posZ,
                            minX,
                            minY,
                            minZ,
                            maxX,
                            maxY,
                            maxZ,
                            displayName,
                            blockCount,
                            nextLoaded,
                            explicitConnectedUuids.size()
                    )
            );
        }
    }

    private static final class Slot {
        DirectoryEntry entry;
        int dimListIndex;

        Slot(DirectoryEntry entry, int dimListIndex) {
            this.entry = entry;
            this.dimListIndex = dimListIndex;
        }
    }

    private final Map<UUID, Slot> byUuid = new HashMap<>();
    private final Map<ResourceKey<Level>, ArrayList<Slot>> byDimension = new HashMap<>();

    public StructureDirectorySavedData() {}

    public static SavedData.Factory<StructureDirectorySavedData> factory() {
        return new SavedData.Factory<>(StructureDirectorySavedData::new, StructureDirectorySavedData::load, null);
    }

    public static StructureDirectorySavedData getOrCreate(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        ServerLevel overworld = server.overworld();
        return overworld.getDataStorage().computeIfAbsent(factory(), DATA_NAME);
    }

    /**
     * O(1) zero-allocation check for whether a dimension currently indexes at least one structure.
     */
    public boolean hasAnyStoredStructures(ResourceKey<Level> dimension) {
        Objects.requireNonNull(dimension, "dimension");
        ArrayList<Slot> list = byDimension.get(dimension);
        return list != null && !list.isEmpty();
    }

    /**
     * O(1) check for whether {@code subLevelUuid} currently exists in any dimension (loaded or unloaded).
     * Used during unpack preflight to prevent duplicate-UUID structures after partial dimension rollback.
     */
    public boolean isLive(UUID subLevelUuid) {
        Objects.requireNonNull(subLevelUuid, "subLevelUuid");
        return byUuid.containsKey(subLevelUuid);
    }

    public @Nullable DirectoryEntry get(UUID subLevelUuid) {
        Objects.requireNonNull(subLevelUuid, "subLevelUuid");
        Slot slot = byUuid.get(subLevelUuid);
        return slot == null ? null : slot.entry;
    }

    public int size() {
        return byUuid.size();
    }

    public int countInDimension(ResourceKey<Level> dimension) {
        Objects.requireNonNull(dimension, "dimension");
        ArrayList<Slot> list = byDimension.get(dimension);
        return list == null ? 0 : list.size();
    }

    /**
     * Zero-allocation, early-stopping iteration over all indexed structures in {@code dimension}.
     */
    public void forEachStructure(ResourceKey<Level> dimension, StructureVisitor visitor) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(visitor, "visitor");
        ArrayList<Slot> list = byDimension.get(dimension);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            if (!visitor.visit(list.get(i).entry.summary())) {
                return;
            }
        }
    }

    public void upsert(DirectoryEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Slot existing = byUuid.get(entry.subLevelUuid());
        if (existing == null) {
            ArrayList<Slot> list = byDimension.computeIfAbsent(entry.dimension(), k -> new ArrayList<>());
            Slot slot = new Slot(entry, list.size());
            list.add(slot);
            byUuid.put(entry.subLevelUuid(), slot);
        } else if (existing.entry.dimension().equals(entry.dimension())) {
            existing.entry = entry;
        } else {
            removeFromDimList(existing);
            ArrayList<Slot> nextList = byDimension.computeIfAbsent(entry.dimension(), k -> new ArrayList<>());
            existing.entry = entry;
            existing.dimListIndex = nextList.size();
            nextList.add(existing);
        }
        setDirty();
    }

    public boolean setLoaded(UUID subLevelUuid, boolean loaded) {
        Objects.requireNonNull(subLevelUuid, "subLevelUuid");
        Slot slot = byUuid.get(subLevelUuid);
        if (slot == null) {
            return false;
        }
        if (slot.entry.loaded() == loaded) {
            return true;
        }
        slot.entry = slot.entry.withLoaded(loaded);
        return true;
    }

    public boolean remove(UUID subLevelUuid) {
        Objects.requireNonNull(subLevelUuid, "subLevelUuid");
        Slot removed = byUuid.remove(subLevelUuid);
        if (removed == null) {
            return false;
        }
        removeFromDimList(removed);
        setDirty();
        return true;
    }

    private void removeFromDimList(Slot slot) {
        ResourceKey<Level> dim = slot.entry.dimension();
        ArrayList<Slot> list = byDimension.get(dim);
        if (list == null) {
            return;
        }
        int idx = slot.dimListIndex;
        int lastIdx = list.size() - 1;
        if (idx < 0 || idx > lastIdx || list.get(idx) != slot) {
            list.remove(slot);
        } else if (idx == lastIdx) {
            list.remove(lastIdx);
        } else {
            Slot swapped = list.remove(lastIdx);
            list.set(idx, swapped);
            swapped.dimListIndex = idx;
        }
        slot.dimListIndex = -1;
        if (list.isEmpty()) {
            byDimension.remove(dim);
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, @Nullable HolderLookup.Provider registries) {
        tag.putInt("version", FORMAT_VERSION);
        var entries = new ListTag();
        for (Slot slot : byUuid.values()) {
            entries.add(writeEntry(slot.entry));
        }
        tag.put("entries", entries);
        return tag;
    }

    public static StructureDirectorySavedData load(CompoundTag tag, @Nullable HolderLookup.Provider registries) {
        var data = new StructureDirectorySavedData();
        if (!tag.contains("entries", Tag.TAG_LIST)) {
            return data;
        }
        ListTag list = tag.getList("entries", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            DirectoryEntry entry = readEntry(list.getCompound(i));
            if (entry != null) {
                data.putLoadedFromDisk(entry);
            }
        }
        return data;
    }

    private void putLoadedFromDisk(DirectoryEntry entry) {
        Slot existing = byUuid.get(entry.subLevelUuid());
        if (existing != null) {
            removeFromDimList(existing);
            byUuid.remove(entry.subLevelUuid());
        }
        ArrayList<Slot> list = byDimension.computeIfAbsent(entry.dimension(), k -> new ArrayList<>());
        Slot slot = new Slot(entry, list.size());
        list.add(slot);
        byUuid.put(entry.subLevelUuid(), slot);
    }

    private static CompoundTag writeEntry(DirectoryEntry entry) {
        var tag = new CompoundTag();
        tag.putUUID("uuid", entry.subLevelUuid());
        tag.putString("dimension", entry.dimension().location().toString());
        tag.putDouble("pos_x", entry.posX());
        tag.putDouble("pos_y", entry.posY());
        tag.putDouble("pos_z", entry.posZ());
        tag.putDouble("min_x", entry.minX());
        tag.putDouble("min_y", entry.minY());
        tag.putDouble("min_z", entry.minZ());
        tag.putDouble("max_x", entry.maxX());
        tag.putDouble("max_y", entry.maxY());
        tag.putDouble("max_z", entry.maxZ());
        if (entry.displayName() != null) {
            tag.putString("display_name", entry.displayName());
        }
        tag.putInt("block_count", entry.blockCount());
        if (!entry.explicitConnectedUuids().isEmpty()) {
            var connected = new ListTag();
            for (UUID id : entry.explicitConnectedUuids()) {
                connected.add(NbtUtils.createUUID(id));
            }
            tag.put("explicit_connected_uuids", connected);
        }
        return tag;
    }

    private static @Nullable DirectoryEntry readEntry(CompoundTag tag) {
        if (!tag.hasUUID("uuid") || !tag.contains("dimension", Tag.TAG_STRING)) {
            return null;
        }
        ResourceLocation dimId = ResourceLocation.tryParse(tag.getString("dimension"));
        if (dimId == null) {
            return null;
        }
        ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION, dimId);
        UUID uuid = tag.getUUID("uuid");
        String displayName = tag.contains("display_name", Tag.TAG_STRING) ? tag.getString("display_name") : null;
        int blockCount = Math.max(0, tag.getInt("block_count"));

        List<UUID> connected;
        if (tag.contains("explicit_connected_uuids", Tag.TAG_LIST)) {
            ListTag connList = tag.getList("explicit_connected_uuids", Tag.TAG_INT_ARRAY);
            var ids = new ArrayList<UUID>(connList.size());
            for (Tag entry : connList) {
                ids.add(NbtUtils.loadUUID(entry));
            }
            connected = ids;
        } else {
            connected = Collections.emptyList();
        }

        return new DirectoryEntry(
                uuid,
                dimension,
                tag.getDouble("pos_x"),
                tag.getDouble("pos_y"),
                tag.getDouble("pos_z"),
                tag.getDouble("min_x"),
                tag.getDouble("min_y"),
                tag.getDouble("min_z"),
                tag.getDouble("max_x"),
                tag.getDouble("max_y"),
                tag.getDouble("max_z"),
                displayName,
                blockCount,
                false,
                connected
        );
    }
}

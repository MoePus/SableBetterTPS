package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.spi.BlockEntityVisitor;
import com.moepus.sablebettertps.api.migration.spi.MigrationQuery;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Pooled, allocation-free implementation of {@link MigrationQuery}.
 *
 * <p>Block entity lists are indexed once per bound sub-level into reused buckets; block palette
 * sets are populated lazily on the first {@link #mayContainBlock} or {@link #mayContainBlockTag}
 * call by scanning only non-empty section palettes (never the 4096-entry bit storage).
 */
public final class MigrationQueryImpl implements MigrationQuery {
    private final Reference2ObjectOpenHashMap<BlockEntityType<?>, ObjectArrayList<BlockEntity>> blockEntitiesByType =
            new Reference2ObjectOpenHashMap<>();
    private final ObjectArrayList<ObjectArrayList<BlockEntity>> listPool = new ObjectArrayList<>();
    private final ReferenceOpenHashSet<Block> presentBlocks = new ReferenceOpenHashSet<>();
    private final ObjectArrayList<Block> presentBlockList = new ObjectArrayList<>();
    private final Predicate<BlockState> paletteCollector = state -> {
        Block block = state.getBlock();
        if (presentBlocks.add(block)) {
            presentBlockList.add(block);
        }
        return false;
    };

    private ServerLevel sourceLevel;
    private ServerSubLevel subLevel;
    private UUID subLevelId;
    private int relativePlotX;
    private int relativePlotZ;
    private boolean blockEntitiesBuilt;
    private boolean blockPaletteBuilt;
    private boolean hasGlobalPalette;
    private boolean active;

    public void bind(ServerLevel level, ServerSubLevel sub) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(sub, "sub");
        resetBuckets();
        this.sourceLevel = level;
        this.subLevel = sub;
        this.subLevelId = sub.getUniqueId();
        ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
        int originX = container != null ? container.getOrigin().x : 0;
        int originZ = container != null ? container.getOrigin().y : 0;
        this.relativePlotX = sub.getPlot().plotPos.x - originX;
        this.relativePlotZ = sub.getPlot().plotPos.z - originZ;
        this.blockEntitiesBuilt = false;
        this.blockPaletteBuilt = false;
        this.hasGlobalPalette = false;
        this.active = true;
    }

    public void deactivate() {
        this.active = false;
        this.sourceLevel = null;
        this.subLevel = null;
        this.subLevelId = null;
        this.relativePlotX = 0;
        this.relativePlotZ = 0;
        resetBuckets();
        this.blockEntitiesBuilt = false;
        this.blockPaletteBuilt = false;
        this.hasGlobalPalette = false;
    }

    private void checkActive() {
        if (!active) {
            throw new IllegalStateException("MigrationQuery accessed outside its active callback scope");
        }
    }

    private void resetBuckets() {
        if (!blockEntitiesByType.isEmpty()) {
            var it = blockEntitiesByType.values().iterator();
            while (it.hasNext()) {
                ObjectArrayList<BlockEntity> bucket = it.next();
                bucket.clear();
                listPool.add(bucket);
            }
            blockEntitiesByType.clear();
        }
        presentBlocks.clear();
        presentBlockList.clear();
    }

    private void ensureBlockEntitiesBuilt() {
        if (blockEntitiesBuilt) {
            return;
        }
        blockEntitiesBuilt = true;
        for (PlotChunkHolder holder : subLevel.getPlot().getLoadedChunks()) {
            var chunk = holder.getChunk();
            if (chunk == null) {
                continue;
            }
            for (BlockEntity be : chunk.getBlockEntities().values()) {
                if (be == null || be.isRemoved()) {
                    continue;
                }
                BlockEntityType<?> type = be.getType();
                ObjectArrayList<BlockEntity> bucket = blockEntitiesByType.get(type);
                if (bucket == null) {
                    bucket = listPool.isEmpty() ? new ObjectArrayList<>(4) : listPool.pop();
                    blockEntitiesByType.put(type, bucket);
                }
                bucket.add(be);
            }
        }
    }

    private void ensureBlockPaletteBuilt() {
        if (blockPaletteBuilt) {
            return;
        }
        blockPaletteBuilt = true;
        hasGlobalPalette = false;
        presentBlocks.clear();
        presentBlockList.clear();
        for (PlotChunkHolder holder : subLevel.getPlot().getLoadedChunks()) {
            var chunk = holder.getChunk();
            if (chunk == null) {
                continue;
            }
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length; i++) {
                LevelChunkSection section = sections[i];
                if (section == null || section.hasOnlyAir()) {
                    continue;
                }
                // PalettedContainer.maybeHas only inspects Palette entries (never the 4096-entry
                // BitStorage). Because paletteCollector always returns false, a true return value
                // indicates a GlobalPalette whose maybeHas unconditionally returns true.
                if (section.maybeHas(paletteCollector)) {
                    hasGlobalPalette = true;
                    return;
                }
            }
        }
    }

    @Override
    public ServerLevel sourceLevel() {
        checkActive();
        return sourceLevel;
    }

    @Override
    public ServerSubLevel subLevel() {
        checkActive();
        return subLevel;
    }

    @Override
    public UUID subLevelId() {
        checkActive();
        return subLevelId;
    }

    @Override
    public int relativePlotX() {
        checkActive();
        return relativePlotX;
    }

    @Override
    public int relativePlotZ() {
        checkActive();
        return relativePlotZ;
    }

    @Override
    public boolean mayContainBlockEntity(BlockEntityType<?> type) {
        checkActive();
        Objects.requireNonNull(type, "type");
        ensureBlockEntitiesBuilt();
        ObjectArrayList<BlockEntity> bucket = blockEntitiesByType.get(type);
        return bucket != null && !bucket.isEmpty();
    }

    @Override
    public boolean mayContainBlock(Block block) {
        checkActive();
        Objects.requireNonNull(block, "block");
        ensureBlockPaletteBuilt();
        if (hasGlobalPalette) {
            return true;
        }
        return presentBlocks.contains(block);
    }

    @Override
    public boolean mayContainBlockTag(TagKey<Block> tag) {
        checkActive();
        Objects.requireNonNull(tag, "tag");
        ensureBlockPaletteBuilt();
        if (hasGlobalPalette) {
            return true;
        }
        for (int i = 0, n = presentBlockList.size(); i < n; i++) {
            Block block = presentBlockList.get(i);
            if (block.builtInRegistryHolder().is(tag)) {
                return true;
            }
        }
        return false;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends BlockEntity> void forEachBlockEntity(BlockEntityType<T> type, BlockEntityVisitor<T> visitor) {
        checkActive();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(visitor, "visitor");
        ensureBlockEntitiesBuilt();
        ObjectArrayList<BlockEntity> bucket = blockEntitiesByType.get(type);
        if (bucket == null || bucket.isEmpty()) {
            return;
        }
        int size = bucket.size();
        for (int i = 0; i < size; i++) {
            T be = (T) bucket.get(i);
            if (!visitor.visit(be.getBlockPos(), be)) {
                return;
            }
        }
    }
}

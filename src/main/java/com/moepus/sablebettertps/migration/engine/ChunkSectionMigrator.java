// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.api.migration.spi.StructureMigrationContributor;
import com.moepus.sablebettertps.migration.nbt.PlotNbtRemapper;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedChunk;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedPlotOrigin;
import com.moepus.sablebettertps.migration.vault.StructureArchiveCodec.ArchivedSubLevel;
import com.moepus.sablebettertps.rapier.SafeMotionReader;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import dev.ryanhcode.sable.api.physics.PhysicsPipeline;
import dev.ryanhcode.sable.api.schematic.SubLevelSchematicSerializationContext;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.platform.SableChunkEventPlatform;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot;
import dev.ryanhcode.sable.util.SableNBTUtils;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.neoforged.neoforge.common.world.LevelChunkAuxiliaryLightManager;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.slf4j.Logger;

/**
 * Handles chunk/section capture, zero-unpack live copying, archive serialization/deserialization,
 * block entity and scheduled-tick translation, heightmap/attachment/aux-light migration, Sable
 * physics/subsystem registration, contributor state capture/restore, and center-of-mass aligned
 * rigid body restoration.
 */
public final class ChunkSectionMigrator {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String INTERNAL_CHUNK_EXTRAS_KEY = "sablebettertps:chunk_extras";

    private static final it.unimi.dsi.fastutil.Function<BlockPos, BlockPos> IDENTITY_BLOCK_POS =
            obj -> obj instanceof BlockPos pos ? pos : null;

    private static final @Nullable Field NON_EMPTY_BLOCK_COUNT_FIELD = resolveNonEmptyBlockCountField();

    private static final Codec<PalettedContainer<BlockState>> BLOCK_STATE_CODEC =
            PalettedContainer.codecRW(
                    Block.BLOCK_STATE_REGISTRY,
                    BlockState.CODEC,
                    PalettedContainer.Strategy.SECTION_STATES,
                    Blocks.AIR.defaultBlockState()
            );

    private ChunkSectionMigrator() {}

    /**
     * In-memory zero-unpack snapshot of a live sub-level for cross-dimension teleportation.
     * {@code srcPlotX} and {@code srcPlotZ} are zero-based relative plot indices within the source
     * container ({@code 0..127} for the default grid).
     */
    public record LiveSubLevelSnapshot(
            UUID subLevelUuid,
            int srcPlotX,
            int srcPlotZ,
            int minSectionY,
            int maxSectionY,
            int blockCount,
            @Nullable String displayName,
            Pose3d logicalPose,
            Vector3d linearVelocity,
            Vector3d angularVelocity,
            @Nullable CompoundTag userDataTag,
            List<UUID> explicitConnectedUuids,
            List<LiveChunkSnapshot> chunks,
            List<EntityMigrationPipeline.CapturedResidentEntity> plotResidents,
            CompoundTag modData
    ) {}

    public record LiveChunkSnapshot(
            int localChunkX,
            int localChunkZ,
            Map<Integer, PalettedContainer<BlockState>> sectionsByAbsY,
            List<CompoundTag> blockEntities,
            ListTag blockTicks,
            ListTag fluidTicks,
            @Nullable CompoundTag attachmentsTag,
            @Nullable ListTag auxLightsTag
    ) {}

    public record CapturedArchiveEntry(
            ArchivedSubLevel archivedSubLevel,
            List<EntityMigrationPipeline.CapturedResidentEntity> plotResidents
    ) {}

    public record SectionRange(int minSectionY, int maxSectionY, int blockCount) {
        public boolean isEmpty() {
            return blockCount == 0 || minSectionY > maxSectionY;
        }
    }

    public static int relativePlotX(ServerSubLevelContainer container, ServerLevelPlot plot) {
        return plot.plotPos.x - container.getOrigin().x;
    }

    public static int relativePlotZ(ServerSubLevelContainer container, ServerLevelPlot plot) {
        return plot.plotPos.z - container.getOrigin().y;
    }

    /**
     * Scans a live sub-level's non-empty sections in O(sections) time using each section's
     * maintained non-empty block counter.
     */
    public static SectionRange measureOccupiedSections(ServerSubLevel subLevel) {
        int minSec = Integer.MAX_VALUE;
        int maxSec = Integer.MIN_VALUE;
        int blockCount = 0;

        for (PlotChunkHolder holder : subLevel.getPlot().getLoadedChunks()) {
            LevelChunk chunk = holder.getChunk();
            if (chunk == null) {
                continue;
            }
            int chunkMinSec = chunk.getMinSection();
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length; i++) {
                LevelChunkSection section = sections[i];
                if (section == null || section.hasOnlyAir()) {
                    continue;
                }
                int absY = chunkMinSec + i;
                if (absY < minSec) minSec = absY;
                if (absY > maxSec) maxSec = absY;
                blockCount += countNonAirBlocks(section);
            }
        }
        return new SectionRange(minSec, maxSec, blockCount);
    }

    /**
     * Captures a live sub-level into a zero-unpack in-memory snapshot for cross-dimension teleport.
     *
     * <p>Clears any active {@link SubLevelSchematicSerializationContext} while saving block entities
     * so schematic-aware block entities serialize their full unmodified references.
     */
    public static LiveSubLevelSnapshot captureLiveSnapshot(
            ServerLevel srcLevel,
            ServerSubLevelContainer srcContainer,
            ServerSubLevel subLevel,
            List<UUID> explicitConnectedUuids,
            MigrationQueryImpl sharedQuery
    ) {
        ServerLevelPlot plot = subLevel.getPlot();
        int srcRelPlotX = relativePlotX(srcContainer, plot);
        int srcRelPlotZ = relativePlotZ(srcContainer, plot);
        long gameTime = srcLevel.getGameTime();
        var liveChunks = new ArrayList<LiveChunkSnapshot>();
        int minSec = Integer.MAX_VALUE;
        int maxSec = Integer.MIN_VALUE;
        int blockCount = 0;

        SubLevelSchematicSerializationContext prevCtx = SubLevelSchematicSerializationContext.getCurrentContext();
        SubLevelSchematicSerializationContext.setCurrentContext(null);
        try {
            for (PlotChunkHolder holder : plot.getLoadedChunks()) {
                LevelChunk chunk = holder.getChunk();
                if (chunk == null) {
                    continue;
                }
                ChunkPos localPos = plot.toLocal(chunk.getPos());
                var sectionsByAbsY = new TreeMap<Integer, PalettedContainer<BlockState>>();
                int chunkMinSec = chunk.getMinSection();
                LevelChunkSection[] sections = chunk.getSections();
                for (int i = 0; i < sections.length; i++) {
                    LevelChunkSection sec = sections[i];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    int absY = chunkMinSec + i;
                    if (absY < minSec) minSec = absY;
                    if (absY > maxSec) maxSec = absY;
                    blockCount += countNonAirBlocks(sec);
                    sectionsByAbsY.put(absY, sec.getStates().copy());
                }
                ListTag blockTicks = saveBlockTicks(chunk, gameTime);
                ListTag fluidTicks = saveFluidTicks(chunk, gameTime);
                CompoundTag attachmentsTag = captureChunkAttachments(srcLevel, chunk);
                ListTag auxLightsTag = captureAuxLights(srcLevel, chunk);
                if (sectionsByAbsY.isEmpty()
                        && chunk.getBlockEntities().isEmpty()
                        && blockTicks.isEmpty()
                        && fluidTicks.isEmpty()
                        && attachmentsTag == null
                        && auxLightsTag == null) {
                    continue;
                }

                var beTags = new ArrayList<CompoundTag>(chunk.getBlockEntities().size());
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be == null || be.isRemoved()) {
                        continue;
                    }
                    beTags.add(be.saveWithFullMetadata(srcLevel.registryAccess()));
                }

                liveChunks.add(new LiveChunkSnapshot(
                        localPos.x, localPos.z, sectionsByAbsY, beTags, blockTicks, fluidTicks,
                        attachmentsTag, auxLightsTag));
            }
        } finally {
            SubLevelSchematicSerializationContext.setCurrentContext(prevCtx);
        }

        if (minSec > maxSec) {
            minSec = srcLevel.getMinSection();
            maxSec = minSec;
        }

        Vector3d linVel = new Vector3d();
        Vector3d angVel = new Vector3d();
        readMotion(subLevel, linVel, angVel);

        List<EntityMigrationPipeline.CapturedResidentEntity> plotResidents =
                EntityMigrationPipeline.capturePlotResidentsForTeleport(srcLevel, subLevel);
        CompoundTag modData = captureContributors(srcLevel, subLevel, sharedQuery);

        return new LiveSubLevelSnapshot(
                subLevel.getUniqueId(),
                srcRelPlotX,
                srcRelPlotZ,
                minSec,
                maxSec,
                blockCount,
                subLevel.getName(),
                new Pose3d(subLevel.logicalPose()),
                linVel,
                angVel,
                subLevel.getUserDataTag() == null ? null : subLevel.getUserDataTag().copy(),
                List.copyOf(explicitConnectedUuids),
                liveChunks,
                plotResidents,
                modData
        );
    }

    /**
     * Captures a live sub-level into an {@link ArchivedSubLevel} without mutating any source world
     * entities (side effects are deferred until the commit boundary after durable vault write).
     */
    public static CapturedArchiveEntry captureToArchive(
            ServerLevel srcLevel,
            ServerSubLevelContainer srcContainer,
            ServerSubLevel subLevel,
            List<UUID> explicitConnectedUuids,
            MigrationQueryImpl sharedQuery
    ) {
        ServerLevelPlot plot = subLevel.getPlot();
        int srcRelPlotX = relativePlotX(srcContainer, plot);
        int srcRelPlotZ = relativePlotZ(srcContainer, plot);
        long gameTime = srcLevel.getGameTime();
        var archivedChunks = new ArrayList<ArchivedChunk>();
        var chunkExtrasTag = new CompoundTag();
        int minSec = Integer.MAX_VALUE;
        int maxSec = Integer.MIN_VALUE;
        int blockCount = 0;

        BoundingBox3ic rawBounds = plot.getBoundingBox();
        BoundingBox3i ctxBounds = rawBounds != null ? new BoundingBox3i(rawBounds) : new BoundingBox3i(0, 0, 0, 0, 0, 0);

        SubLevelSchematicSerializationContext prevCtx = SubLevelSchematicSerializationContext.getCurrentContext();
        SubLevelSchematicSerializationContext.setCurrentContext(null);
        try {
            for (PlotChunkHolder holder : plot.getLoadedChunks()) {
                LevelChunk chunk = holder.getChunk();
                if (chunk == null) {
                    continue;
                }
                ChunkPos localPos = plot.toLocal(chunk.getPos());
                var sectionsByAbsY = new TreeMap<Integer, CompoundTag>();
                int chunkMinSec = chunk.getMinSection();
                LevelChunkSection[] sections = chunk.getSections();
                for (int i = 0; i < sections.length; i++) {
                    LevelChunkSection sec = sections[i];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    int absY = chunkMinSec + i;
                    if (absY < minSec) minSec = absY;
                    if (absY > maxSec) maxSec = absY;
                    blockCount += countNonAirBlocks(sec);
                    CompoundTag secTag = new CompoundTag();
                    Tag encoded = BLOCK_STATE_CODEC.encodeStart(NbtOps.INSTANCE, sec.getStates()).getOrThrow();
                    secTag.put("block_states", encoded);
                    sectionsByAbsY.put(absY, secTag);
                }
                List<CompoundTag> blockTicks = toCompoundList(saveBlockTicks(chunk, gameTime));
                List<CompoundTag> fluidTicks = toCompoundList(saveFluidTicks(chunk, gameTime));
                CompoundTag attachmentsTag = captureChunkAttachments(srcLevel, chunk);
                ListTag auxLightsTag = captureAuxLights(srcLevel, chunk);
                if (sectionsByAbsY.isEmpty()
                        && chunk.getBlockEntities().isEmpty()
                        && blockTicks.isEmpty()
                        && fluidTicks.isEmpty()
                        && attachmentsTag == null
                        && auxLightsTag == null) {
                    continue;
                }

                var beTags = new ArrayList<CompoundTag>(chunk.getBlockEntities().size());
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be == null || be.isRemoved()) {
                        continue;
                    }
                    beTags.add(be.saveWithFullMetadata(srcLevel.registryAccess()));
                }

                archivedChunks.add(new ArchivedChunk(
                        localPos.x, localPos.z, sectionsByAbsY, beTags, blockTicks, fluidTicks));

                if (attachmentsTag != null || auxLightsTag != null) {
                    var extra = new CompoundTag();
                    if (attachmentsTag != null) {
                        extra.put("attachments", attachmentsTag);
                    }
                    if (auxLightsTag != null) {
                        extra.put("aux_lights", auxLightsTag);
                    }
                    chunkExtrasTag.put(Long.toString(localPos.toLong()), extra);
                }
            }
        } finally {
            SubLevelSchematicSerializationContext.setCurrentContext(prevCtx);
        }

        if (minSec > maxSec) {
            minSec = srcLevel.getMinSection();
            maxSec = minSec;
        }

        Vector3d linVel = new Vector3d();
        Vector3d angVel = new Vector3d();
        boolean hasMotion = readMotion(subLevel, linVel, angVel) && linVel.isFinite() && angVel.isFinite();

        List<EntityMigrationPipeline.CapturedResidentEntity> plotResidents =
                EntityMigrationPipeline.capturePlotResidentsForPack(srcLevel, subLevel);
        var residentTags = new ArrayList<CompoundTag>(plotResidents.size());
        for (var resident : plotResidents) {
            residentTags.add(resident.fullEntityTag());
        }

        CompoundTag modData = captureContributors(srcLevel, subLevel, sharedQuery);
        if (!chunkExtrasTag.isEmpty()) {
            modData.put(INTERNAL_CHUNK_EXTRAS_KEY, chunkExtrasTag);
        }
        CompoundTag localBoundsTag = writeBounds3i(ctxBounds);

        var archived = new ArchivedSubLevel(
                subLevel.getUniqueId(),
                new ArchivedPlotOrigin(srcRelPlotX, minSec, srcRelPlotZ),
                maxSec,
                blockCount,
                subLevel.getName(),
                SableNBTUtils.writePose3d(subLevel.logicalPose()),
                localBoundsTag,
                hasMotion ? SableNBTUtils.writeVector3d(linVel) : null,
                hasMotion ? SableNBTUtils.writeVector3d(angVel) : null,
                subLevel.getUserDataTag() == null ? null : subLevel.getUserDataTag().copy(),
                explicitConnectedUuids,
                archivedChunks,
                residentTags,
                modData
        );
        return new CapturedArchiveEntry(archived, plotResidents);
    }

    /**
     * Stages a live snapshot into a newly allocated target {@link ServerSubLevel} in {@code dstLevel},
     * priming heightmaps, unpacking scheduled ticks via {@code startTickingChunk}, restoring chunk
     * attachments/aux lights, registering all chunk sections with Rapier and Sable's block/physics
     * subsystems, and aligning the rigid body pose to its center of mass without position jump.
     */
    public static ServerSubLevel stageFromLiveSnapshot(
            ServerLevel dstLevel,
            ServerSubLevelContainer dstContainer,
            int dstPlotX,
            int dstPlotZ,
            PlotDelta delta,
            GroupStaging groupLookup,
            Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> groupMappings,
            LiveSubLevelSnapshot snapshot,
            Pose3dc rootOldPose,
            Vector3dc rootTargetPos,
            Quaterniondc deltaRotation
    ) {
        Quaterniond memberTargetOri = new Quaterniond(deltaRotation).mul(snapshot.logicalPose().orientation()).normalize();
        Vector3d initialWorldPos = new Vector3d(snapshot.logicalPose().position()).sub(rootOldPose.position());
        deltaRotation.transform(initialWorldPos);
        initialWorldPos.add(rootTargetPos);

        Pose3d initialPose = makePose(initialWorldPos, memberTargetOri, new Vector3d());
        ServerSubLevel dstSub = (ServerSubLevel) dstContainer.allocateSubLevel(
                snapshot.subLevelUuid(), dstPlotX, dstPlotZ, initialPose);
        groupLookup.allocated(dstSub);
        ServerLevelPlot dstPlot = dstSub.getPlot();
        Registry<Biome> biomeRegistry = dstLevel.registryAccess().registryOrThrow(Registries.BIOME);
        Holder<Biome> defaultBiome = biomeRegistry.getHolderOrThrow(Biomes.PLAINS);

        var stagedChunks = new ArrayList<StagedChunkSections>(snapshot.chunks().size());

        SubLevelSchematicSerializationContext prevCtx = SubLevelSchematicSerializationContext.getCurrentContext();
        SubLevelSchematicSerializationContext loadCtx = createIdentityLoadContext(groupMappings);
        SubLevelSchematicSerializationContext.setCurrentContext(loadCtx);
        try {
            for (LiveChunkSnapshot chunkSnap : snapshot.chunks()) {
                ChunkPos localPos = new ChunkPos(chunkSnap.localChunkX(), chunkSnap.localChunkZ());
                ChunkPos globalPos = dstPlot.toGlobal(localPos);

                LevelChunkSection[] dstSections = createEmptySections(dstLevel, defaultBiome);
                int dstMinSec = dstLevel.getMinSection();
                var occupiedSections = new ArrayList<StagedSection>(chunkSnap.sectionsByAbsY().size());

                for (var entry : chunkSnap.sectionsByAbsY().entrySet()) {
                    int dstSecY = entry.getKey() + delta.deltaSectionY();
                    int idx = dstSecY - dstMinSec;
                    if (idx < 0 || idx >= dstSections.length) {
                        throw new IllegalStateException("Section Y out of destination bounds: " + dstSecY);
                    }
                    PalettedContainer<BlockState> statesCopy = entry.getValue().copy();
                    PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
                            biomeRegistry.asHolderIdMap(), defaultBiome, PalettedContainer.Strategy.SECTION_BIOMES);
                    LevelChunkSection dstSection = new LevelChunkSection(statesCopy, biomes);
                    dstSection.recalcBlockCounts();
                    dstSections[idx] = dstSection;
                    if (!dstSection.hasOnlyAir()) {
                        occupiedSections.add(new StagedSection(dstSecY, dstSection));
                    }
                }

                LevelChunkTicks<Block> blockTicks = buildTranslatedBlockTicks(chunkSnap.blockTicks(), globalPos, delta);
                LevelChunkTicks<Fluid> fluidTicks = buildTranslatedFluidTicks(chunkSnap.fluidTicks(), globalPos, delta);

                LevelChunk dstChunk = new LevelChunk(
                        dstLevel, globalPos, UpgradeData.EMPTY, blockTicks, fluidTicks, 0L, dstSections, null, null);
                Heightmap.primeHeightmaps(dstChunk, ChunkStatus.FULL.heightmapsAfter());
                restoreChunkAttachments(dstLevel, dstChunk, chunkSnap.attachmentsTag(), groupLookup);
                restoreAuxLights(dstLevel, dstChunk, chunkSnap.auxLightsTag(), delta);
                loadTranslatedBlockEntities(dstLevel, dstChunk, chunkSnap.blockEntities(), delta, groupLookup, dstSub.getUniqueId());

                PlotChunkHolder holder = PlotChunkHolder.create(dstLevel, globalPos, dstPlot.getLightEngine(), dstChunk);
                dstPlot.addChunkHolder(localPos, holder, true);
                dstLevel.startTickingChunk(dstChunk);
                stagedChunks.add(new StagedChunkSections(dstChunk, globalPos, occupiedSections));
            }
        } finally {
            SubLevelSchematicSerializationContext.setCurrentContext(prevCtx);
        }

        registerStagedChunksWithSubsystems(dstLevel, dstContainer, dstSub, dstPlot, stagedChunks);

        if (snapshot.displayName() != null) {
            dstSub.setName(snapshot.displayName());
        }
        if (snapshot.userDataTag() != null) {
            dstSub.setUserDataTag(snapshot.userDataTag().copy());
        }

        Vector3d rotatedLinVel = new Vector3d(snapshot.linearVelocity());
        Vector3d rotatedAngVel = new Vector3d(snapshot.angularVelocity());
        deltaRotation.transform(rotatedLinVel);
        deltaRotation.transform(rotatedAngVel);

        finalizeRigidBodyPoseAndVelocity(
                dstContainer, dstSub, delta, rootOldPose, snapshot.logicalPose(),
                rootTargetPos, deltaRotation, rotatedLinVel, rotatedAngVel);
        restoreContributors(dstLevel, dstSub, delta, snapshot.modData());
        return dstSub;
    }

    /**
     * Stages an {@link ArchivedSubLevel} into a newly allocated target {@link ServerSubLevel} in
     * {@code dstLevel}.
     */
    public static ServerSubLevel stageFromArchive(
            ServerLevel dstLevel,
            ServerSubLevelContainer dstContainer,
            int dstPlotX,
            int dstPlotZ,
            PlotDelta delta,
            GroupStaging groupLookup,
            Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> groupMappings,
            ArchivedSubLevel archived,
            Pose3dc rootOldPose,
            Pose3dc memberOldPose,
            Vector3dc rootTargetPos,
            Quaterniondc deltaRotation
    ) {
        Quaterniond memberTargetOri = new Quaterniond(deltaRotation).mul(memberOldPose.orientation()).normalize();
        Vector3d initialWorldPos = new Vector3d(memberOldPose.position()).sub(rootOldPose.position());
        deltaRotation.transform(initialWorldPos);
        initialWorldPos.add(rootTargetPos);

        Pose3d initialPose = makePose(initialWorldPos, memberTargetOri, new Vector3d());
        ServerSubLevel dstSub = (ServerSubLevel) dstContainer.allocateSubLevel(
                archived.subLevelUuid(), dstPlotX, dstPlotZ, initialPose);
        groupLookup.allocated(dstSub);
        ServerLevelPlot dstPlot = dstSub.getPlot();
        Registry<Biome> biomeRegistry = dstLevel.registryAccess().registryOrThrow(Registries.BIOME);
        Holder<Biome> defaultBiome = biomeRegistry.getHolderOrThrow(Biomes.PLAINS);

        CompoundTag chunkExtras = archived.modData().contains(INTERNAL_CHUNK_EXTRAS_KEY, Tag.TAG_COMPOUND)
                ? archived.modData().getCompound(INTERNAL_CHUNK_EXTRAS_KEY)
                : null;
        var stagedChunks = new ArrayList<StagedChunkSections>(archived.chunks().size());

        SubLevelSchematicSerializationContext prevCtx = SubLevelSchematicSerializationContext.getCurrentContext();
        SubLevelSchematicSerializationContext loadCtx = createIdentityLoadContext(groupMappings);
        SubLevelSchematicSerializationContext.setCurrentContext(loadCtx);
        try {
            for (ArchivedChunk chunkSnap : archived.chunks()) {
                ChunkPos localPos = new ChunkPos(chunkSnap.localChunkX(), chunkSnap.localChunkZ());
                ChunkPos globalPos = dstPlot.toGlobal(localPos);

                LevelChunkSection[] dstSections = createEmptySections(dstLevel, defaultBiome);
                int dstMinSec = dstLevel.getMinSection();
                var occupiedSections = new ArrayList<StagedSection>(chunkSnap.sectionsByAbsY().size());

                for (var entry : chunkSnap.sectionsByAbsY().entrySet()) {
                    int dstSecY = entry.getKey() + delta.deltaSectionY();
                    int idx = dstSecY - dstMinSec;
                    if (idx < 0 || idx >= dstSections.length) {
                        throw new IllegalStateException("Archived section Y out of destination bounds: " + dstSecY);
                    }
                    CompoundTag secTag = entry.getValue();
                    PalettedContainer<BlockState> states = BLOCK_STATE_CODEC
                            .parse(NbtOps.INSTANCE, secTag.get("block_states"))
                            .getOrThrow();
                    PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
                            biomeRegistry.asHolderIdMap(), defaultBiome, PalettedContainer.Strategy.SECTION_BIOMES);
                    LevelChunkSection dstSection = new LevelChunkSection(states, biomes);
                    dstSection.recalcBlockCounts();
                    dstSections[idx] = dstSection;
                    if (!dstSection.hasOnlyAir()) {
                        occupiedSections.add(new StagedSection(dstSecY, dstSection));
                    }
                }

                LevelChunkTicks<Block> blockTicks = buildTranslatedBlockTicks(
                        fromCompoundList(chunkSnap.blockTicks()), globalPos, delta);
                LevelChunkTicks<Fluid> fluidTicks = buildTranslatedFluidTicks(
                        fromCompoundList(chunkSnap.fluidTicks()), globalPos, delta);

                LevelChunk dstChunk = new LevelChunk(
                        dstLevel, globalPos, UpgradeData.EMPTY, blockTicks, fluidTicks, 0L, dstSections, null, null);
                Heightmap.primeHeightmaps(dstChunk, ChunkStatus.FULL.heightmapsAfter());
                if (chunkExtras != null) {
                    String extraKey = Long.toString(localPos.toLong());
                    if (chunkExtras.contains(extraKey, Tag.TAG_COMPOUND)) {
                        CompoundTag extra = chunkExtras.getCompound(extraKey);
                        if (extra.contains("attachments", Tag.TAG_COMPOUND)) {
                            restoreChunkAttachments(dstLevel, dstChunk, extra.getCompound("attachments"), groupLookup);
                        }
                        if (extra.contains("aux_lights", Tag.TAG_LIST)) {
                            restoreAuxLights(dstLevel, dstChunk, extra.getList("aux_lights", Tag.TAG_COMPOUND), delta);
                        }
                    }
                }
                loadTranslatedBlockEntities(dstLevel, dstChunk, chunkSnap.blockEntities(), delta, groupLookup, dstSub.getUniqueId());

                PlotChunkHolder holder = PlotChunkHolder.create(dstLevel, globalPos, dstPlot.getLightEngine(), dstChunk);
                dstPlot.addChunkHolder(localPos, holder, true);
                dstLevel.startTickingChunk(dstChunk);
                stagedChunks.add(new StagedChunkSections(dstChunk, globalPos, occupiedSections));
            }
        } finally {
            SubLevelSchematicSerializationContext.setCurrentContext(prevCtx);
        }

        registerStagedChunksWithSubsystems(dstLevel, dstContainer, dstSub, dstPlot, stagedChunks);

        if (archived.displayName() != null) {
            dstSub.setName(archived.displayName());
        }
        if (archived.userDataTag() != null) {
            dstSub.setUserDataTag(archived.userDataTag().copy());
        }

        Vector3d linVel = archived.linearVelocityTag() != null
                ? SableNBTUtils.readVector3d(archived.linearVelocityTag())
                : new Vector3d();
        Vector3d angVel = archived.angularVelocityTag() != null
                ? SableNBTUtils.readVector3d(archived.angularVelocityTag())
                : new Vector3d();
        deltaRotation.transform(linVel);
        deltaRotation.transform(angVel);

        finalizeRigidBodyPoseAndVelocity(
                dstContainer, dstSub, delta, rootOldPose, memberOldPose,
                rootTargetPos, deltaRotation, linVel, angVel);
        restoreContributors(dstLevel, dstSub, delta, archived.modData());
        return dstSub;
    }

    /**
     * Registers mounted plot chunks and non-empty sections with Sable's platform chunk hooks,
     * heat-map/buoyancy/actor block subsystems, physics ticket manager, and Rapier voxel pipeline.
     */
    private static void registerStagedChunksWithSubsystems(
            ServerLevel dstLevel,
            ServerSubLevelContainer dstContainer,
            ServerSubLevel dstSub,
            ServerLevelPlot dstPlot,
            List<StagedChunkSections> stagedChunks
    ) {
        var physicsSystem = dstContainer.physicsSystem();
        var ticketManager = physicsSystem.getTicketManager();
        var pipeline = physicsSystem.getPipeline();
        var heatMap = dstSub.getHeatMapManager();
        var floatingBlocks = dstSub.getFloatingBlockController();
        var mutablePos = new BlockPos.MutableBlockPos();

        for (StagedChunkSections staged : stagedChunks) {
            SableChunkEventPlatform.INSTANCE.onPlotChunkLoaded(staged.chunk());
            ChunkPos globalPos = staged.globalPos();
            int baseX = globalPos.getMinBlockX();
            int baseZ = globalPos.getMinBlockZ();

            for (StagedSection sec : staged.sections()) {
                int secY = sec.absSectionY();
                int baseY = secY << 4;
                LevelChunkSection section = sec.section();
                for (int by = 0; by < 16; by++) {
                    int wy = baseY + by;
                    for (int bz = 0; bz < 16; bz++) {
                        int wz = baseZ + bz;
                        for (int bx = 0; bx < 16; bx++) {
                            BlockState state = section.getBlockState(bx, by, bz);
                            if (state.isAir()) {
                                continue;
                            }
                            mutablePos.set(baseX + bx, wy, wz);
                            BlockPos immutablePos = mutablePos.immutable();
                            heatMap.onSolidAdded(immutablePos);
                            floatingBlocks.queueAddFloatingBlock(state, immutablePos);
                            dstPlot.onBlockChange(immutablePos, state);
                        }
                    }
                }
                ticketManager.addTicketForSection(dstLevel, SectionPos.of(globalPos.x, secY, globalPos.z));
                pipeline.handleChunkSectionAddition(section, globalPos.x, secY, globalPos.z, true);
            }
        }
    }

    /**
     * Recomputes the sub-level's center of mass, aligns {@link Pose3d} to
     * {@code selfMassTracker.getCenterOfMass()} without world-space jump relative to
     * {@code memberOldPose}, pushes mass stats via {@code pipeline.onStatsChanged(sub)}, teleports
     * the Rapier rigid body, and restores true rotated velocities directly (bypassing
     * {@code VELOCITY_RETAINED_ON_LOAD}).
     */
    public static void finalizeRigidBodyPoseAndVelocity(
            ServerSubLevelContainer container,
            ServerSubLevel sub,
            PlotDelta delta,
            Pose3dc rootOldPose,
            Pose3dc memberOldPose,
            Vector3dc rootTargetPos,
            Quaterniondc deltaRotation,
            Vector3dc linearVelocity,
            Vector3dc angularVelocity
    ) {
        sub.getPlot().updateBoundingBox();
        sub.buildMassTracker();
        sub.updateMergedMassData(1.0f);

        Vector3dc comNew = sub.getSelfMassTracker() != null ? sub.getSelfMassTracker().getCenterOfMass() : null;
        if (comNew == null || !comNew.isFinite()) {
            BoundingBox3ic b = sub.getPlot().getBoundingBox();
            if (b != null) {
                comNew = new Vector3d(
                        (b.minX() + (double) b.maxX() + 1.0) * 0.5,
                        (b.minY() + (double) b.maxY() + 1.0) * 0.5,
                        (b.minZ() + (double) b.maxZ() + 1.0) * 0.5
                );
            } else {
                BlockPos center = sub.getPlot().getCenterBlock();
                comNew = new Vector3d(center.getX() + 0.5, center.getY() + 0.5, center.getZ() + 0.5);
            }
        }

        Vector3d comOld = new Vector3d(
                comNew.x() - delta.deltaBlockX(),
                comNew.y() - delta.deltaBlockY(),
                comNew.z() - delta.deltaBlockZ()
        );
        Vector3d oldComWorld = memberOldPose.transformPosition(new Vector3d(comOld));
        Vector3d alignedWorldCom = new Vector3d(oldComWorld).sub(rootOldPose.position());
        deltaRotation.transform(alignedWorldCom);
        alignedWorldCom.add(rootTargetPos);

        Quaterniond memberTargetOri = new Quaterniond(deltaRotation).mul(memberOldPose.orientation()).normalize();
        Pose3d alignedPose = makePose(alignedWorldCom, memberTargetOri, comNew);
        sub.logicalPose().set(alignedPose);

        PhysicsPipeline pipeline = container.physicsSystem().getPipeline();
        pipeline.onStatsChanged(sub);
        pipeline.teleport(sub, alignedPose.position(), alignedPose.orientation());
        sub.updateLastPose();

        pipeline.resetVelocity(sub);
        if (linearVelocity != null && angularVelocity != null
                && linearVelocity.isFinite() && angularVelocity.isFinite()
                && (linearVelocity.lengthSquared() > 1e-8 || angularVelocity.lengthSquared() > 1e-8)) {
            pipeline.addLinearAndAngularVelocity(sub, linearVelocity, angularVelocity);
        }
        pipeline.wakeUp(sub);
        sub.updateBoundingBox();
        sub.forceUpdateGlobalBounds();
    }

    /**
     * Reads current linear and angular velocity safely from the physics pipeline.
     */
    public static boolean readMotion(ServerSubLevel sub, Vector3d linear, Vector3d angular) {
        ServerSubLevelContainer container = SubLevelContainer.getContainer(sub.getLevel());
        if (sub.isRemoved() || container == null) {
            return false;
        }
        PhysicsPipeline pipeline = container.physicsSystem().getPipeline();
        if (pipeline instanceof SafeMotionReader reader) {
            return reader.sablebettertps$tryReadBodyMotion(sub, linear, angular);
        }
        if (sub.getRuntimeId() < 0 || container.getSubLevel(sub.getUniqueId()) != sub) {
            return false;
        }
        try {
            pipeline.getLinearVelocity(sub, linear);
            pipeline.getAngularVelocity(sub, angular);
            return true;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return false;
        }
    }

    /**
     * Captures external contributor state using O(1) {@code mayAffect} pre-check short-circuiting.
     * Keys are written only when {@code capture} returns {@code true}.
     */
    public static CompoundTag captureContributors(
            ServerLevel srcLevel,
            ServerSubLevel subLevel,
            MigrationQueryImpl sharedQuery
    ) {
        var modData = new CompoundTag();
        List<StructureMigrationContributor> contributors = SableStructureApi.migrationContributors();
        if (contributors.isEmpty()) {
            return modData;
        }
        sharedQuery.bind(srcLevel, subLevel);
        try {
            int count = contributors.size();
            for (int i = 0; i < count; i++) {
                StructureMigrationContributor contributor = contributors.get(i);
                if (!contributor.mayAffect(sharedQuery)) {
                    continue;
                }
                CompoundTag entryTag = new CompoundTag();
                if (contributor.capture(sharedQuery, entryTag)) {
                    modData.put(contributor.modId(), entryTag);
                }
            }
        } finally {
            sharedQuery.deactivate();
        }
        return modData;
    }

    /**
     * Invokes {@link StructureMigrationContributor#beforeSourceRemove(com.moepus.sablebettertps.api.migration.MigrationQuery)}
     * for contributors that match {@code mayAffect} on {@code subLevel}.
     */
    public static void notifyContributorsBeforeSourceRemove(
            ServerLevel srcLevel,
            ServerSubLevel subLevel,
            MigrationQueryImpl sharedQuery
    ) {
        List<StructureMigrationContributor> contributors = SableStructureApi.migrationContributors();
        if (contributors.isEmpty()) {
            return;
        }
        sharedQuery.bind(srcLevel, subLevel);
        try {
            int count = contributors.size();
            for (int i = 0; i < count; i++) {
                StructureMigrationContributor contributor = contributors.get(i);
                try {
                    if (!contributor.mayAffect(sharedQuery)) continue;
                    contributor.beforeSourceRemove(sharedQuery);
                } catch (Throwable ex) {
                    LOGGER.error("Contributor {} failed during beforeSourceRemove for {}",
                            contributor.modId(), subLevel.getUniqueId(), ex);
                }
            }
        } finally {
            sharedQuery.deactivate();
        }
    }

    /**
     * Restores contributor state selectively by iterating only {@code modData.getAllKeys()}.
     */
    public static void restoreContributors(
            ServerLevel dstLevel,
            ServerSubLevel dstSubLevel,
            PlotDelta delta,
            CompoundTag modData
    ) {
        if (modData == null || modData.isEmpty()) {
            return;
        }
        List<StructureMigrationContributor> contributors = SableStructureApi.migrationContributors();
        if (contributors.isEmpty()) {
            return;
        }
        Map<String, StructureMigrationContributor> byId = new HashMap<>(contributors.size());
        for (int i = 0; i < contributors.size(); i++) {
            StructureMigrationContributor c = contributors.get(i);
            byId.put(c.modId(), c);
        }
        for (String modId : modData.getAllKeys()) {
            if (INTERNAL_CHUNK_EXTRAS_KEY.equals(modId)) {
                continue;
            }
            StructureMigrationContributor contributor = byId.get(modId);
            if (contributor == null) {
                continue;
            }
            contributor.restore(dstLevel, dstSubLevel, delta, modData.getCompound(modId).copy());
        }
    }

    private static Pose3d makePose(Vector3dc position, Quaterniondc orientation, Vector3dc rotationPoint) {
        Pose3d pose = new Pose3d();
        pose.position().set(position);
        pose.orientation().set(orientation);
        pose.rotationPoint().set(rotationPoint);
        return pose;
    }

    /**
     * Builds a {@code PLACE} schematic context whose block-position transforms are identity because
     * {@link PlotNbtRemapper} has already translated every plot-space coordinate in the copied BE
     * NBT exactly once. Mappings remain populated with each member's preserved UUID and target pose
     * so schematic-aware block entities retain inter-sub-level links without double-shifting.
     */
    private static SubLevelSchematicSerializationContext createIdentityLoadContext(
            Map<UUID, SubLevelSchematicSerializationContext.SchematicMapping> groupMappings
    ) {
        SubLevelSchematicSerializationContext ctx = new SubLevelSchematicSerializationContext(
                SubLevelSchematicSerializationContext.Type.PLACE,
                new BoundingBox3i(0, 0, 0, 0, 0, 0)
        );
        ctx.setPlaceTransform(IDENTITY_BLOCK_POS);
        ctx.setSetupTransform(IDENTITY_BLOCK_POS);
        for (var entry : groupMappings.entrySet()) {
            SubLevelSchematicSerializationContext.SchematicMapping orig = entry.getValue();
            ctx.getMappings().put(entry.getKey(), new SubLevelSchematicSerializationContext.SchematicMapping(
                    orig.newCorner(), orig.newOrientation(), orig.newUUID(), IDENTITY_BLOCK_POS));
        }
        return ctx;
    }

    private static LevelChunkSection[] createEmptySections(ServerLevel level, Holder<Biome> defaultBiome) {
        Registry<Biome> biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        int count = level.getSectionsCount();
        LevelChunkSection[] sections = new LevelChunkSection[count];
        for (int i = 0; i < count; i++) {
            PalettedContainer<BlockState> states = new PalettedContainer<>(
                    Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
            PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
                    biomeRegistry.asHolderIdMap(), defaultBiome, PalettedContainer.Strategy.SECTION_BIOMES);
            sections[i] = new LevelChunkSection(states, biomes);
        }
        return sections;
    }

    private static void loadTranslatedBlockEntities(
            ServerLevel dstLevel,
            LevelChunk dstChunk,
            List<CompoundTag> beTags,
            PlotDelta selfDelta,
            GroupStaging groupLookup,
            UUID owner
    ) {
        if (beTags.isEmpty()) {
            return;
        }
        int dx = selfDelta.deltaBlockX();
        int dy = selfDelta.deltaBlockY();
        int dz = selfDelta.deltaBlockZ();

        for (CompoundTag rawTag : beTags) {
            CompoundTag copy = rawTag.copy();
            PlotNbtRemapper.remap(copy, groupLookup);
            if (!selfDelta.isZero()
                    && copy.contains("x", Tag.TAG_INT)
                    && copy.contains("y", Tag.TAG_INT)
                    && copy.contains("z", Tag.TAG_INT)) {
                BlockPos origPos = BlockEntity.getPosFromTag(rawTag);
                copy.putInt("x", origPos.getX() + dx);
                copy.putInt("y", origPos.getY() + dy);
                copy.putInt("z", origPos.getZ() + dz);
            }
            groupLookup.remap(owner, rawTag, copy);
            BlockPos newPos = BlockEntity.getPosFromTag(copy);
            BlockState state = dstChunk.getBlockState(newPos);
            BlockEntity be = BlockEntity.loadStatic(newPos, state, copy, dstLevel.registryAccess());
            if (be == null) {
                throw new IllegalStateException("Could not restore block entity at " + newPos);
            }
            dstChunk.setBlockEntity(be);
        }
    }

    private static @Nullable CompoundTag captureChunkAttachments(ServerLevel level, LevelChunk chunk) {
        CompoundTag tag = chunk.writeAttachmentsToNBT(level.registryAccess());
        return (tag == null || tag.isEmpty()) ? null : tag;
    }

    private static void restoreChunkAttachments(
            ServerLevel level,
            LevelChunk chunk,
            @Nullable CompoundTag attachmentsTag,
            PlotNbtRemapper.PlotLookup groupLookup
    ) {
        if (attachmentsTag == null || attachmentsTag.isEmpty()) {
            return;
        }
        CompoundTag copy = attachmentsTag.copy();
        PlotNbtRemapper.remap(copy, groupLookup);
        chunk.readAttachmentsFromNBT(level.registryAccess(), copy);
    }

    private static @Nullable ListTag captureAuxLights(ServerLevel level, LevelChunk chunk) {
        LevelChunkAuxiliaryLightManager aux = chunk.getAuxLightManager(chunk.getPos());
        if (aux == null) {
            return null;
        }
        ListTag tag = aux.serializeNBT(level.registryAccess());
        return (tag == null || tag.isEmpty()) ? null : tag;
    }

    private static void restoreAuxLights(
            ServerLevel level,
            LevelChunk chunk,
            @Nullable ListTag auxLightsTag,
            PlotDelta delta
    ) {
        if (auxLightsTag == null || auxLightsTag.isEmpty()) {
            return;
        }
        LevelChunkAuxiliaryLightManager aux = chunk.getAuxLightManager(chunk.getPos());
        if (aux == null) {
            return;
        }
        var translated = new ListTag();
        for (int i = 0; i < auxLightsTag.size(); i++) {
            CompoundTag entry = auxLightsTag.getCompound(i).copy();
            if (!delta.isZero() && entry.contains("pos", Tag.TAG_LONG)) {
                entry.putLong("pos", delta.translatePackedBlockPos(entry.getLong("pos")));
            }
            translated.add(entry);
        }
        aux.deserializeNBT(level.registryAccess(), translated);
    }

    private static ListTag saveBlockTicks(LevelChunk chunk, long gameTime) {
        Tag saved = chunk.getTicksForSerialization().blocks().save(
                gameTime, block -> BuiltInRegistries.BLOCK.getKey(block).toString());
        return saved instanceof ListTag list ? list : new ListTag();
    }

    private static ListTag saveFluidTicks(LevelChunk chunk, long gameTime) {
        Tag saved = chunk.getTicksForSerialization().fluids().save(
                gameTime, fluid -> BuiltInRegistries.FLUID.getKey(fluid).toString());
        return saved instanceof ListTag list ? list : new ListTag();
    }

    private static LevelChunkTicks<Block> buildTranslatedBlockTicks(
            ListTag rawTicks,
            ChunkPos dstGlobalPos,
            PlotDelta delta
    ) {
        if (rawTicks == null || rawTicks.isEmpty()) {
            return new LevelChunkTicks<>();
        }
        ListTag translated = translateTickList(rawTicks, delta);
        return LevelChunkTicks.load(translated,
                id -> Optional.ofNullable(ResourceLocation.tryParse(id)).flatMap(BuiltInRegistries.BLOCK::getOptional),
                dstGlobalPos);
    }

    private static LevelChunkTicks<Fluid> buildTranslatedFluidTicks(
            ListTag rawTicks,
            ChunkPos dstGlobalPos,
            PlotDelta delta
    ) {
        if (rawTicks == null || rawTicks.isEmpty()) {
            return new LevelChunkTicks<>();
        }
        ListTag translated = translateTickList(rawTicks, delta);
        return LevelChunkTicks.load(translated,
                id -> Optional.ofNullable(ResourceLocation.tryParse(id)).flatMap(BuiltInRegistries.FLUID::getOptional),
                dstGlobalPos);
    }

    private static ListTag translateTickList(ListTag rawTicks, PlotDelta delta) {
        var out = new ListTag();
        int dx = delta.deltaBlockX();
        int dy = delta.deltaBlockY();
        int dz = delta.deltaBlockZ();
        for (int i = 0; i < rawTicks.size(); i++) {
            CompoundTag t = rawTicks.getCompound(i).copy();
            if (!delta.isZero()) {
                t.putInt("x", t.getInt("x") + dx);
                t.putInt("y", t.getInt("y") + dy);
                t.putInt("z", t.getInt("z") + dz);
            }
            out.add(t);
        }
        return out;
    }

    private static List<CompoundTag> toCompoundList(ListTag listTag) {
        var out = new ArrayList<CompoundTag>(listTag.size());
        for (int i = 0; i < listTag.size(); i++) {
            out.add(listTag.getCompound(i).copy());
        }
        return out;
    }

    private static ListTag fromCompoundList(List<CompoundTag> list) {
        var out = new ListTag();
        for (CompoundTag tag : list) {
            out.add(tag.copy());
        }
        return out;
    }

    private static CompoundTag writeBounds3i(BoundingBox3ic b) {
        var tag = new CompoundTag();
        tag.putInt("minX", b.minX());
        tag.putInt("minY", b.minY());
        tag.putInt("minZ", b.minZ());
        tag.putInt("maxX", b.maxX());
        tag.putInt("maxY", b.maxY());
        tag.putInt("maxZ", b.maxZ());
        return tag;
    }

    private static @Nullable Field resolveNonEmptyBlockCountField() {
        try {
            Field f = LevelChunkSection.class.getDeclaredField("nonEmptyBlockCount");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    private static int countNonAirBlocks(LevelChunkSection section) {
        if (section.hasOnlyAir()) {
            return 0;
        }
        if (NON_EMPTY_BLOCK_COUNT_FIELD != null) {
            try {
                int count = NON_EMPTY_BLOCK_COUNT_FIELD.getShort(section);
                if (count > 0) {
                    return count;
                }
            } catch (IllegalAccessException ignored) {
            }
        }
        int count = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (!section.getBlockState(x, y, z).isAir()) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private record StagedSection(int absSectionY, LevelChunkSection section) {}

    private record StagedChunkSections(LevelChunk chunk, ChunkPos globalPos, List<StagedSection> sections) {}
}

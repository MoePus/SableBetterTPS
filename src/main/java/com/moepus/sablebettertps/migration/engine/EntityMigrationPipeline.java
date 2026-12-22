package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.SableStructureApi;
import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.api.migration.spi.StructureMigrationContributor;
import com.moepus.sablebettertps.collision.SubLevelVoxelScan;
import com.moepus.sablebettertps.migration.nbt.PlotNbtRemapper;
import com.moepus.sablebettertps.tracking.PlayerTrackingPurger;
import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.api.entity.EntitySubLevelUtil;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.mixinterface.entity.entity_sublevel_collision.EntityMovementExtension;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.tracking_points.SubLevelTrackingPointSavedData;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.slf4j.Logger;

/**
 * Dual-pipeline entity migration handler strictly bifurcated by {@link EntitySubLevelUtil#shouldKick(Entity)}.
 *
 * <ul>
 *   <li><b>Pipeline A (Plot-resident, {@code !shouldKick})</b>: Contraptions, super-glue, seats,
 *       minecarts, paintings, item frames, and other sub-level fixtures that stay inside the plot
 *       and retain their UUIDs across plot translation.</li>
 *   <li><b>Pipeline B (World-space accompanying, {@code shouldKick})</b>: Players, mobs, items, and
 *       world vehicles selected by 3-stage geometric filtering + strong-binding union + riding tree
 *       closure (strictly excluding Plot-resident vehicles from world-space teleportation), then
 *       rebuilt in 5 steps with per-entity fault isolation.</li>
 * </ul>
 */
public final class EntityMigrationPipeline {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String CREATE_SEAT_CLASS = "com.simibubi.create.content.contraptions.actors.seat.SeatEntity";
    private static final String CREATE_CONTRAPTION_CLASS = "com.simibubi.create.content.contraptions.AbstractContraptionEntity";
    private static final double WORLD_AABB_MARGIN = 2.0;
    private static final double LOCAL_SUPPORT_BELOW = 2.5;
    private static final double LOCAL_SUPPORT_ABOVE = 1.5;

    private EntityMigrationPipeline() {}

    public record CapturedResidentEntity(
            UUID uuid,
            CompoundTag fullEntityTag,
            double x,
            double y,
            double z
    ) {}

    public record CapturedWorldEntity(
            Entity entity,
            UUID uuid,
            UUID owningSubLevelId,
            Vector3d localPos,
            Vector3d worldVel,
            float yRot,
            float xRot,
            @Nullable UUID vehicleUuid
    ) {}

    public record WorldEntityPlan(
            List<CapturedWorldEntity> entities,
            Map<UUID, List<UUID>> ridingTree
    ) {
        public static final WorldEntityPlan EMPTY = new WorldEntityPlan(List.of(), Map.of());
    }

    /**
     * Collects all live Plot-resident entities ({@code !shouldKick}) inside {@code subLevel}'s plot.
     */
    public static List<Entity> collectPlotResidentEntities(ServerLevel level, ServerSubLevel subLevel) {
        LevelPlot plot = subLevel.getPlot();
        AABB plotAabb = plotWorldBounds(level, plot);
        return level.getEntities((Entity) null, plotAabb,
                e -> e.isAlive() && !e.isRemoved() && !EntitySubLevelUtil.shouldKick(e) && plot.contains(e.position()));
    }

    /**
     * Collects all entities currently inside {@code subLevel}'s plot that should be kicked back to
     * world space ({@code shouldKick}).
     */
    public static List<Entity> collectKickablePlotEntities(ServerLevel level, ServerSubLevel subLevel) {
        LevelPlot plot = subLevel.getPlot();
        AABB plotAabb = plotWorldBounds(level, plot);
        return level.getEntities((Entity) null, plotAabb,
                e -> e.isAlive() && !e.isRemoved() && EntitySubLevelUtil.shouldKick(e) && plot.contains(e.position()));
    }

    /**
     * Side-effect-free capture of Plot-resident fixtures for vault packing.
     *
     * <p>Skips temporary {@code SeatEntity} instances, preserves live passenger positions across
     * {@code entity.save(tag)} (guarding against contraption save hooks mutating passenger
     * positions), and strips {@code Passengers} from copied entity NBT tags so no living passengers
     * are serialized into the archive.
     */
    public static List<CapturedResidentEntity> capturePlotResidentsForPack(
            ServerLevel level,
            ServerSubLevel subLevel
    ) {
        List<Entity> residents = collectPlotResidentEntities(level, subLevel);
        var captured = new ArrayList<CapturedResidentEntity>(residents.size());
        for (Entity entity : residents) {
            if (!entity.isAlive() || entity.isRemoved() || isSeatEntity(entity)) {
                continue;
            }
            CompoundTag tag = new CompoundTag();
            if (saveResidentEntityPreservingPassengers(entity, tag)) {
                Vec3 pos = entity.trackingPosition();
                captured.add(new CapturedResidentEntity(entity.getUUID(), tag, pos.x, pos.y, pos.z));
            }
        }
        return captured;
    }

    /**
     * Commit-time entity teardown for vault packing (invoked only after durable vault write):
     * <ol>
     *   <li>Recursively ejects passengers from all {@code SeatEntity} and {@code AbstractContraptionEntity}</li>
     *   <li>Discards pure temporary {@code SeatEntity} instances</li>
     *   <li>Kicks all ejected and remaining {@code shouldKick} entities safely back to the source world</li>
     *   <li>Purges archived Plot-resident entities so {@code removeSubLevel} cannot kick duplicates</li>
     * </ol>
     */
    public static void finalizeSourcePackEntities(
            ServerLevel srcLevel,
            ServerSubLevel subLevel,
            List<CapturedResidentEntity> captured
    ) {
        List<Entity> residents = collectPlotResidentEntities(srcLevel, subLevel);
        var seatsToDiscard = new ArrayList<Entity>();
        var ejectedPassengers = new ArrayList<Entity>();
        for (Entity entity : residents) {
            if (isSeatEntity(entity) || isAbstractContraptionEntity(entity)) {
                ejectPassengersRecursively(entity, ejectedPassengers);
            }
            if (isSeatEntity(entity)) {
                seatsToDiscard.add(entity);
            }
        }

        var kickedIds = new HashSet<UUID>();
        for (Entity ejected : ejectedPassengers) {
            if (ejected.isAlive() && !ejected.isRemoved()
                    && EntitySubLevelUtil.shouldKick(ejected)
                    && kickedIds.add(ejected.getUUID())) {
                try {
                    EntitySubLevelUtil.kickEntity(subLevel, ejected);
                } catch (Throwable ex) {
                    LOGGER.warn("Failed kicking ejected passenger {} out of sub-level {} during pack commit",
                            ejected.getUUID(), subLevel.getUniqueId(), ex);
                }
            }
        }

        for (Entity kickable : collectKickablePlotEntities(srcLevel, subLevel)) {
            if (!kickedIds.add(kickable.getUUID())) {
                continue;
            }
            try {
                EntitySubLevelUtil.kickEntity(subLevel, kickable);
            } catch (Throwable ex) {
                LOGGER.warn("Failed kicking entity {} out of sub-level {} during pack commit",
                        kickable.getUUID(), subLevel.getUniqueId(), ex);
            }
        }

        for (Entity seat : seatsToDiscard) {
            if (!seat.isRemoved()) {
                seat.discard();
            }
        }

        purgeSourcePlotResidents(srcLevel, captured);
    }

    /**
     * Captures Plot-resident entities ({@code !shouldKick}) for cross-dimension live teleport
     * without ejecting contraption structures, stripping serialized {@code Passengers} to prevent
     * ghost passenger duplication and preserving live passenger coordinates across {@code save}.
     */
    public static List<CapturedResidentEntity> capturePlotResidentsForTeleport(
            ServerLevel level,
            ServerSubLevel subLevel
    ) {
        List<Entity> residents = collectPlotResidentEntities(level, subLevel);
        var captured = new ArrayList<CapturedResidentEntity>(residents.size());
        for (Entity entity : residents) {
            CompoundTag tag = new CompoundTag();
            if (saveResidentEntityPreservingPassengers(entity, tag)) {
                Vec3 pos = entity.trackingPosition();
                captured.add(new CapturedResidentEntity(entity.getUUID(), tag, pos.x, pos.y, pos.z));
            }
        }
        return captured;
    }

    /**
     * Removes migrated or packed Plot-resident entities from {@code srcLevel} right before removing
     * the source sub-level during commit.
     */
    public static void purgeSourcePlotResidents(ServerLevel srcLevel, List<CapturedResidentEntity> captured) {
        for (CapturedResidentEntity entry : captured) {
            Entity existing = srcLevel.getEntity(entry.uuid());
            if (existing != null && !existing.isRemoved()) {
                existing.remove(Entity.RemovalReason.CHANGED_DIMENSION);
            }
        }
    }

    /**
     * Materializes captured Plot-resident entities into {@code dstLevel} with coordinates translated
     * by {@code groupLookup} and primary entity position translated by {@code selfDelta}.
     *
     * <p>Entities returning {@code false} from {@link Entity#repositionEntityAfterLoad()} (such as
     * {@code Painting} and other {@code BlockAttachedEntity} subclasses) rely on their remapped
     * {@code TileX/TileY/TileZ} anchor and are never overwritten with {@code setPos}.
     *
     * @return list of spawned entities so callers can roll them back if a subsequent staging step fails
     */
    public static List<Entity> spawnPlotResidents(
            ServerLevel dstLevel,
            List<CapturedResidentEntity> captured,
            PlotDelta selfDelta,
            PlotNbtRemapper.PlotLookup groupLookup
    ) {
        var spawned = new ArrayList<Entity>(captured.size());
        double dx = selfDelta.deltaBlockX();
        double dy = selfDelta.deltaBlockY();
        double dz = selfDelta.deltaBlockZ();

        for (CapturedResidentEntity entry : captured) {
            CompoundTag tag = entry.fullEntityTag().copy();
            tag.remove("Passengers");
            PlotNbtRemapper.remap(tag, groupLookup);
            setEntityPosTag(tag, entry.x() + dx, entry.y() + dy, entry.z() + dz);
            Entity created = EntityType.loadEntityRecursive(tag, dstLevel, entity -> {
                if (!(entity instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity)) {
                    entity.setPos(entry.x() + dx, entry.y() + dy, entry.z() + dz);
                }
                return entity;
            });
            if (created != null) {
                if (dstLevel.addFreshEntity(created)) {
                    spawned.add(created);
                } else {
                    created.discard();
                }
            }
        }
        return spawned;
    }

    /**
     * Selects world-space accompanying entities ({@code shouldKick}) across the migrating component
     * using 3-stage geometric filtering (AABB -> OBB -> local voxel support), strong-binding union
     * ({@code sable$getTrackingSubLevel()}), and riding-tree closure.
     *
     * <p>Plot-resident vehicles ({@code !shouldKick}, e.g., {@code SeatEntity},
     * {@code AbstractContraptionEntity}, {@code Minecart}) are strictly excluded from the world-space
     * entity list so they remain inside their Plot, while riding links from those vehicles to their
     * world-space passengers are recorded in {@link WorldEntityPlan#ridingTree()} for reconnection.
     */
    public static WorldEntityPlan planWorldEntities(
            ServerLevel srcLevel,
            List<ServerSubLevel> component
    ) {
        if (component.isEmpty()) {
            return WorldEntityPlan.EMPTY;
        }
        var componentById = new LinkedHashMap<UUID, ServerSubLevel>(component.size());
        for (ServerSubLevel sub : component) {
            componentById.put(sub.getUniqueId(), sub);
        }

        var selectedOwners = new LinkedHashMap<Entity, ServerSubLevel>();
        var scratchLocal = new Vector3d();

        for (ServerSubLevel sub : component) {
            BoundingBox3dc wb = sub.boundingBox();
            if (wb == null) {
                continue;
            }
            AABB coarse = new AABB(
                    wb.minX() - WORLD_AABB_MARGIN,
                    wb.minY() - WORLD_AABB_MARGIN,
                    wb.minZ() - WORLD_AABB_MARGIN,
                    wb.maxX() + WORLD_AABB_MARGIN,
                    wb.maxY() + WORLD_AABB_MARGIN,
                    wb.maxZ() + WORLD_AABB_MARGIN
            );

            List<Entity> candidates = srcLevel.getEntities((Entity) null, coarse,
                    e -> e.isAlive() && !e.isRemoved() && EntitySubLevelUtil.shouldKick(e));

            for (Entity entity : candidates) {
                if (selectedOwners.containsKey(entity)) {
                    continue;
                }
                ServerSubLevel tracked = getTrackedSubLevelInGroup(entity, componentById);
                if (tracked != null) {
                    selectedOwners.put(entity, tracked);
                    continue;
                }
                if (passesObbAndVoxelSupport(sub, entity, scratchLocal)) {
                    selectedOwners.put(entity, sub);
                }
            }

            // Include world-space passengers currently riding Plot-resident vehicles inside this sub-level
            for (Entity resident : collectPlotResidentEntities(srcLevel, sub)) {
                collectKickablePassengers(resident, sub, selectedOwners);
            }
        }

        for (ServerPlayer player : srcLevel.players()) {
            if (!player.isAlive() || player.isRemoved() || selectedOwners.containsKey(player)) {
                continue;
            }
            ServerSubLevel tracked = getTrackedSubLevelInGroup(player, componentById);
            if (tracked != null) {
                selectedOwners.put(player, tracked);
            }
        }

        if (selectedOwners.isEmpty()) {
            return WorldEntityPlan.EMPTY;
        }

        // Riding tree closure: collect all shouldKick members of each riding tree, while keeping
        // Plot-resident root/intermediate vehicles strictly out of closedOwners.
        var closedWorldOwners = new LinkedHashMap<Entity, ServerSubLevel>();
        var ridingTreeVehicles = new LinkedHashMap<Entity, ServerSubLevel>();
        for (var entry : selectedOwners.entrySet()) {
            Entity root = entry.getKey().getRootVehicle();
            ServerSubLevel owner = entry.getValue();
            addRidingSubtree(root, owner, closedWorldOwners, ridingTreeVehicles);
        }

        var ridingTree = new HashMap<UUID, List<UUID>>();
        for (Entity vehicle : ridingTreeVehicles.keySet()) {
            List<Entity> passengers = vehicle.getPassengers();
            if (passengers.isEmpty()) {
                continue;
            }
            var passengerIds = new ArrayList<UUID>(passengers.size());
            for (Entity passenger : passengers) {
                if (closedWorldOwners.containsKey(passenger)) {
                    passengerIds.add(passenger.getUUID());
                }
            }
            if (!passengerIds.isEmpty()) {
                ridingTree.put(vehicle.getUUID(), passengerIds);
            }
        }

        var captured = new ArrayList<CapturedWorldEntity>(closedWorldOwners.size());
        for (var entry : closedWorldOwners.entrySet()) {
            Entity entity = entry.getKey();
            ServerSubLevel owner = entry.getValue();
            if (!entity.isAlive() || entity.isRemoved()) {
                continue;
            }
            Vec3 pos = entity.position();
            Vector3d localPos = new Vector3d(pos.x, pos.y, pos.z);
            owner.logicalPose().transformPositionInverse(localPos);
            Vec3 vel = entity.getDeltaMovement();
            Entity vehicle = entity.getVehicle();
            UUID vehicleUuid = (vehicle != null && ridingTreeVehicles.containsKey(vehicle)) ? vehicle.getUUID() : null;

            captured.add(new CapturedWorldEntity(
                    entity,
                    entity.getUUID(),
                    owner.getUniqueId(),
                    localPos,
                    new Vector3d(vel.x, vel.y, vel.z),
                    entity.getYRot(),
                    entity.getXRot(),
                    vehicleUuid
            ));
        }

        return new WorldEntityPlan(captured, ridingTree);
    }

    /**
     * Executes the 5-step world-entity migration during commit with per-entity {@code try-catch}
     * isolation so a single entity failure never aborts source sub-level cleanup.
     *
     * @param deltasBySubLevelId  per-sub-level {@link PlotDelta} (empty or {@link PlotDelta#ZERO} for same-dimension)
     * @param groupLookup         multi-sub-level plot lookup for remapping carried item stacks (null for same-dimension)
     * @param spawnedResidentsById Plot-resident entities newly spawned in {@code dstLevel} for riding reconnection
     * @return number of entities successfully migrated
     */
    public static int migrateWorldEntities(
            ServerLevel srcLevel,
            ServerLevel dstLevel,
            WorldEntityPlan plan,
            Map<UUID, Pose3d> oldPosesById,
            Map<UUID, ServerSubLevel> newSubLevelsById,
            Map<UUID, PlotDelta> deltasBySubLevelId,
            @Nullable PlotNbtRemapper.PlotLookup groupLookup,
            Map<UUID, Entity> spawnedResidentsById
    ) {
        if (plan.entities().isEmpty()) {
            return 0;
        }
        boolean crossDim = srcLevel != dstLevel;
        var migratingIds = new ObjectLinkedOpenHashSet<UUID>(plan.entities().size());
        for (CapturedWorldEntity item : plan.entities()) {
            migratingIds.add(item.uuid());
        }

        // Step 1: Detach external leashes, close interactive containers, and dismount riding links.
        for (CapturedWorldEntity item : plan.entities()) {
            Entity entity = item.entity();
            try {
                if (!entity.isAlive() || entity.isRemoved()) {
                    continue;
                }
                if (entity instanceof Leashable leashable && leashable.isLeashed()) {
                    Entity holder = leashable.getLeashHolder();
                    if (holder == null || !migratingIds.contains(holder.getUUID())) {
                        leashable.dropLeash(true, true);
                    }
                }
                if (entity instanceof ServerPlayer sp && sp.containerMenu != sp.inventoryMenu) {
                    sp.closeContainer();
                }
                if (entity.isPassenger()) {
                    entity.stopRiding();
                }
                if (entity.isVehicle()) {
                    entity.ejectPassengers();
                }
            } catch (Throwable ex) {
                LOGGER.warn("Failed preparing accompanying entity {} for migration", item.uuid(), ex);
            }
        }

        // Step 2 & 3: Transform pose/velocity/orientation (applying owning sub-level PlotDelta) and move each entity.
        var movedEntities = new HashMap<UUID, Entity>(plan.entities().size());
        var movedOwners = new HashMap<UUID, ServerSubLevel>(plan.entities().size());
        var movedDeltas = new HashMap<UUID, PlotDelta>(plan.entities().size());
        int movedCount = 0;

        for (CapturedWorldEntity item : plan.entities()) {
            Entity entity = item.entity();
            try {
                if (!entity.isAlive() || entity.isRemoved()) {
                    continue;
                }
                Pose3dc oldPose = oldPosesById.get(item.owningSubLevelId());
                ServerSubLevel targetSub = newSubLevelsById.get(item.owningSubLevelId());
                if (oldPose == null || targetSub == null) {
                    continue;
                }
                PlotDelta subDelta = deltasBySubLevelId.getOrDefault(item.owningSubLevelId(), PlotDelta.ZERO);
                Pose3dc newPose = targetSub.logicalPose();

                Vector3d targetWorldPos = new Vector3d(
                        item.localPos().x + subDelta.deltaBlockX(),
                        item.localPos().y + subDelta.deltaBlockY(),
                        item.localPos().z + subDelta.deltaBlockZ()
                );
                newPose.transformPosition(targetWorldPos);

                Quaterniond deltaQ = new Quaterniond(newPose.orientation())
                        .mul(new Quaterniond(oldPose.orientation()).invert())
                        .normalize();
                Vector3d targetVel = new Vector3d(item.worldVel());
                deltaQ.transform(targetVel);

                float yawDeltaDeg = (float) Math.toDegrees(extractYawRadians(deltaQ));
                float newYaw = item.yRot() - yawDeltaDeg;
                float newPitch = item.xRot();

                if (crossDim && entity instanceof ServerPlayer sp) {
                    PlayerTrackingPurger.purgeInLevel(srcLevel, sp.getUUID());
                }

                Entity resultEntity;
                if (!crossDim) {
                    if (entity instanceof ServerPlayer sp) {
                        sp.teleportTo(dstLevel, targetWorldPos.x, targetWorldPos.y, targetWorldPos.z, newYaw, newPitch);
                        resultEntity = sp;
                    } else {
                        entity.teleportTo(dstLevel, targetWorldPos.x, targetWorldPos.y, targetWorldPos.z,
                                Set.of(), newYaw, newPitch);
                        resultEntity = entity;
                    }
                    resultEntity.setDeltaMovement(targetVel.x, targetVel.y, targetVel.z);
                    resultEntity.hurtMarked = true;
                } else {
                    DimensionTransition transition = new DimensionTransition(
                            dstLevel,
                            new Vec3(targetWorldPos.x, targetWorldPos.y, targetWorldPos.z),
                            new Vec3(targetVel.x, targetVel.y, targetVel.z),
                            newYaw,
                            newPitch,
                            DimensionTransition.DO_NOTHING
                    );
                    resultEntity = entity.changeDimension(transition);
                }

                if (resultEntity != null) {
                    movedEntities.put(item.uuid(), resultEntity);
                    movedOwners.put(item.uuid(), targetSub);
                    movedDeltas.put(item.uuid(), subDelta);
                    movedCount++;
                }
            } catch (Throwable ex) {
                LOGGER.error("Failed migrating accompanying entity {} to {}", item.uuid(), dstLevel.dimension().location(), ex);
            }
        }

        // Step 4: Reconnect riding tree by UUID (supporting both world vehicles and Plot-resident vehicles).
        for (var entry : plan.ridingTree().entrySet()) {
            UUID vehicleId = entry.getKey();
            Entity vehicle = movedEntities.get(vehicleId);
            if (vehicle == null && spawnedResidentsById != null) {
                vehicle = spawnedResidentsById.get(vehicleId);
            }
            if (vehicle == null) {
                vehicle = dstLevel.getEntity(vehicleId);
            }
            if (vehicle == null || !vehicle.isAlive() || vehicle.isRemoved()) {
                continue;
            }
            boolean attachedAny = false;
            for (UUID passengerId : entry.getValue()) {
                Entity passenger = movedEntities.get(passengerId);
                if (passenger == null || !passenger.isAlive() || passenger.isRemoved()) {
                    continue;
                }
                try {
                    if (passenger.startRiding(vehicle, true)) {
                        attachedAny = true;
                    }
                } catch (Throwable ex) {
                    LOGGER.warn("Failed re-attaching passenger {} to vehicle {}", passengerId, vehicleId, ex);
                }
            }
            if (attachedAny) {
                var packet = new ClientboundSetPassengersPacket(vehicle);
                if (vehicle instanceof ServerPlayer sp) {
                    sp.connection.send(packet);
                }
                for (Entity passenger : vehicle.getPassengers()) {
                    if (passenger instanceof ServerPlayer sp) {
                        sp.connection.send(packet);
                    }
                }
                dstLevel.getChunkSource().broadcast(vehicle, packet);
            }
        }

        // Step 5: Refresh Sable tracking state, fall distance, player connection position, tracking points, and carried items.
        SubLevelTrackingPointSavedData srcTrackingPoints = SubLevelTrackingPointSavedData.getOrLoad(srcLevel);
        SubLevelTrackingPointSavedData dstTrackingPoints = SubLevelTrackingPointSavedData.getOrLoad(dstLevel);
        List<StructureMigrationContributor> contributors = SableStructureApi.migrationContributors();

        for (var entry : movedEntities.entrySet()) {
            Entity moved = entry.getValue();
            ServerSubLevel owner = movedOwners.get(entry.getKey());
            PlotDelta subDelta = movedDeltas.getOrDefault(entry.getKey(), PlotDelta.ZERO);
            try {
                if (moved instanceof EntityMovementExtension ext && owner != null) {
                    ext.sable$setTrackingSubLevel(owner);
                    ext.sable$setLastTrackingSubLevelID(owner.getUniqueId());
                }
                moved.resetFallDistance();
                if (moved instanceof ServerPlayer sp) {
                    sp.connection.resetPosition();
                    if (owner != null) {
                        if (crossDim) {
                            srcTrackingPoints.removeTrackingPoint(sp.getUUID());
                        }
                        dstTrackingPoints.generateTrackingPoint(sp, owner);
                    }
                    if (groupLookup != null) {
                        remapPlayerItems(sp, groupLookup, subDelta, contributors);
                    }
                } else if (moved instanceof ItemEntity itemEntity && groupLookup != null) {
                    ItemStack stack = itemEntity.getItem();
                    if (remapStack(stack, groupLookup, subDelta, contributors)) {
                        itemEntity.setItem(stack);
                    }
                }
            } catch (Throwable ex) {
                LOGGER.warn("Failed refreshing post-migration tracking state for entity {}", entry.getKey(), ex);
            }
        }

        return movedCount;
    }

    /**
     * Saves a Plot-resident entity to NBT while snapshotting and restoring live passenger positions
     * so contraption save mixins cannot leave non-player passengers stranded at plot coordinates,
     * and strips {@code Passengers} from the resulting tag.
     */
    private static boolean saveResidentEntityPreservingPassengers(Entity entity, CompoundTag tag) {
        List<Entity> passengers = entity.getPassengers();
        List<Entity> savedPassengers = null;
        List<Vec3> savedPositions = null;
        if (!passengers.isEmpty()) {
            savedPassengers = new ArrayList<>();
            savedPositions = new ArrayList<>();
            snapshotPassengerPositions(entity, savedPassengers, savedPositions);
        }
        try {
            if (!entity.save(tag)) {
                return false;
            }
            tag.remove("Passengers");
            return true;
        } finally {
            if (savedPassengers != null) {
                for (int i = 0; i < savedPassengers.size(); i++) {
                    Entity p = savedPassengers.get(i);
                    Vec3 orig = savedPositions.get(i);
                    if (!p.isRemoved()) {
                        p.setPosRaw(orig.x, orig.y, orig.z);
                    }
                }
            }
        }
    }

    private static void snapshotPassengerPositions(Entity vehicle, List<Entity> entitiesOut, List<Vec3> positionsOut) {
        for (Entity passenger : vehicle.getPassengers()) {
            entitiesOut.add(passenger);
            positionsOut.add(passenger.position());
            if (passenger.isVehicle()) {
                snapshotPassengerPositions(passenger, entitiesOut, positionsOut);
            }
        }
    }

    private static void remapPlayerItems(
            ServerPlayer player,
            PlotNbtRemapper.PlotLookup groupLookup,
            PlotDelta subDelta,
            List<StructureMigrationContributor> contributors
    ) {
        var inv = player.getInventory();
        boolean anyChanged = remapStackList(inv.items, groupLookup, subDelta, contributors);
        anyChanged |= remapStackList(inv.armor, groupLookup, subDelta, contributors);
        anyChanged |= remapStackList(inv.offhand, groupLookup, subDelta, contributors);
        ItemStack carried = player.containerMenu.getCarried();
        if (!carried.isEmpty() && remapStack(carried, groupLookup, subDelta, contributors)) {
            anyChanged = true;
        }
        if (anyChanged) {
            inv.setChanged();
            player.containerMenu.broadcastChanges();
        }
    }

    private static boolean remapStackList(
            NonNullList<ItemStack> list,
            PlotNbtRemapper.PlotLookup groupLookup,
            PlotDelta subDelta,
            List<StructureMigrationContributor> contributors
    ) {
        boolean changed = false;
        for (int i = 0, n = list.size(); i < n; i++) {
            ItemStack stack = list.get(i);
            if (!stack.isEmpty() && remapStack(stack, groupLookup, subDelta, contributors)) {
                changed = true;
            }
        }
        return changed;
    }

    private static boolean remapStack(
            ItemStack stack,
            PlotNbtRemapper.PlotLookup groupLookup,
            PlotDelta subDelta,
            List<StructureMigrationContributor> contributors
    ) {
        if (stack.isEmpty()) {
            return false;
        }
        boolean changed = PlotNbtRemapper.remap(stack, groupLookup);
        if (!subDelta.isZero() && !contributors.isEmpty()) {
            for (int i = 0, n = contributors.size(); i < n; i++) {
                changed |= contributors.get(i).remapItemStack(stack, subDelta);
            }
        }
        return changed;
    }

    private static boolean passesObbAndVoxelSupport(ServerSubLevel sub, Entity entity, Vector3d scratchLocal) {
        BoundingBox3ic plotBox = sub.getPlot().getBoundingBox();
        if (plotBox == null) {
            return false;
        }
        Vec3 pos = entity.position();
        scratchLocal.set(pos.x, pos.y, pos.z);
        sub.logicalPose().transformPositionInverse(scratchLocal);
        if (!scratchLocal.isFinite()) {
            return false;
        }
        double halfW = entity.getBbWidth() * 0.5 + 0.5;
        double height = entity.getBbHeight();

        if (scratchLocal.x + halfW < plotBox.minX() || scratchLocal.x - halfW > plotBox.maxX() + 1.0
                || scratchLocal.z + halfW < plotBox.minZ() || scratchLocal.z - halfW > plotBox.maxZ() + 1.0
                || scratchLocal.y + height < plotBox.minY() - 0.5
                || scratchLocal.y - LOCAL_SUPPORT_BELOW > plotBox.maxY() + 1.0) {
            return false;
        }

        int minX = (int) Math.floor(scratchLocal.x - halfW);
        int maxX = (int) Math.floor(scratchLocal.x + halfW);
        int minZ = (int) Math.floor(scratchLocal.z - halfW);
        int maxZ = (int) Math.floor(scratchLocal.z + halfW);
        int minY = (int) Math.floor(scratchLocal.y - LOCAL_SUPPORT_BELOW);
        int maxY = (int) Math.floor(scratchLocal.y + height + LOCAL_SUPPORT_ABOVE);

        return SubLevelVoxelScan.hasAnyNonAir(sub, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static @Nullable ServerSubLevel getTrackedSubLevelInGroup(
            Entity entity,
            Map<UUID, ServerSubLevel> group
    ) {
        if (entity instanceof EntityMovementExtension ext) {
            SubLevel tracked = ext.sable$getTrackingSubLevel();
            if (tracked != null) {
                ServerSubLevel match = group.get(tracked.getUniqueId());
                if (match != null) {
                    return match;
                }
            }
            UUID lastId = ext.sable$getLastTrackingSubLevelID();
            if (lastId != null) {
                return group.get(lastId);
            }
        }
        return null;
    }

    private static void collectKickablePassengers(
            Entity vehicle,
            ServerSubLevel owner,
            Map<Entity, ServerSubLevel> out
    ) {
        for (Entity passenger : vehicle.getPassengers()) {
            if (passenger.isAlive() && !passenger.isRemoved()) {
                if (EntitySubLevelUtil.shouldKick(passenger)) {
                    out.putIfAbsent(passenger, owner);
                }
                if (passenger.isVehicle()) {
                    collectKickablePassengers(passenger, owner, out);
                }
            }
        }
    }

    private static void addRidingSubtree(
            Entity node,
            ServerSubLevel owner,
            Map<Entity, ServerSubLevel> worldOut,
            Map<Entity, ServerSubLevel> ridingVehiclesOut
    ) {
        if (node == null || !node.isAlive() || node.isRemoved()) {
            return;
        }
        if (ridingVehiclesOut.putIfAbsent(node, owner) != null) {
            return;
        }
        if (EntitySubLevelUtil.shouldKick(node)) {
            worldOut.putIfAbsent(node, owner);
        }
        for (Entity passenger : node.getPassengers()) {
            addRidingSubtree(passenger, owner, worldOut, ridingVehiclesOut);
        }
    }

    private static void ejectPassengersRecursively(Entity entity, List<Entity> ejectedOut) {
        if (entity == null || !entity.isVehicle()) {
            return;
        }
        List<Entity> snapshot = new ArrayList<>(entity.getPassengers());
        for (Entity passenger : snapshot) {
            ejectPassengersRecursively(passenger, ejectedOut);
            ejectedOut.add(passenger);
        }
        entity.ejectPassengers();
    }

    private static boolean isSeatEntity(Entity entity) {
        return isInstanceOfClassName(entity.getClass(), CREATE_SEAT_CLASS);
    }

    private static boolean isAbstractContraptionEntity(Entity entity) {
        return isInstanceOfClassName(entity.getClass(), CREATE_CONTRAPTION_CLASS);
    }

    private static boolean isInstanceOfClassName(Class<?> clazz, String targetName) {
        for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (cur.getName().equals(targetName)) {
                return true;
            }
        }
        return false;
    }

    private static AABB plotWorldBounds(ServerLevel level, LevelPlot plot) {
        var minChunk = plot.getChunkMin();
        var maxChunk = plot.getChunkMax();
        return new AABB(
                minChunk.getMinBlockX(),
                level.getMinBuildHeight(),
                minChunk.getMinBlockZ(),
                maxChunk.getMaxBlockX() + 1.0,
                level.getMaxBuildHeight(),
                maxChunk.getMaxBlockZ() + 1.0
        );
    }

    private static void setEntityPosTag(CompoundTag tag, double x, double y, double z) {
        var pos = new ListTag();
        pos.add(DoubleTag.valueOf(x));
        pos.add(DoubleTag.valueOf(y));
        pos.add(DoubleTag.valueOf(z));
        tag.put("Pos", pos);
    }

    private static double extractYawRadians(Quaterniond q) {
        double sinyCosp = 2.0 * (q.w * q.y + q.x * q.z);
        double cosyCosp = 1.0 - 2.0 * (q.y * q.y + q.z * q.z);
        return Math.atan2(sinyCosp, cosyCosp);
    }
}

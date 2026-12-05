// Formal-Spec: formal/SableBetterTpsVerify/TwoPhaseStorage.lean sha256:2e776df03c02a85dcdde8f4a82556fa00770215f093e7ac86d5662f1953f4554
// Formal-Spec: formal/tla/AsyncTwoPhaseStorage.cfg sha256:12e2b46b84b1b1aeb230ad786855c8992f540cf46bff0a5a1cc4ca3338d69bfe
// Formal-Spec: formal/tla/AsyncTwoPhaseStorage.tla sha256:09eee253798ee6be2667fff02dd475672f835b5362eac07984a33fade4f02cab
package com.moepus.sablebettertps.storage;

import com.moepus.sablebettertps.rapier.SafeMotionReader;
import com.mojang.serialization.Codec;
import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.SableConfig;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.storage.SubLevelOccupancySavedData;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelData;
import dev.ryanhcode.sable.util.SableNBTUtils;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.joml.Vector3dc;

public final class SubLevelCodec {
    private SubLevelCodec() {}

    public static boolean hasBlocks(LevelPlot plot) {
        for (var holder : plot.getLoadedChunks()) {
            for (var section : holder.getChunk().getSections()) {
                if (!section.hasOnlyAir()) return true;
            }
        }
        return false;
    }

    private static Vector3dc massCenter(ServerSubLevel sub) {
        var tracker = sub.getMassTracker() == null ? null : sub.getSelfMassTracker();
        return tracker == null ? null : tracker.getCenterOfMass();
    }

    private static Vector3dc rotationPoint(ServerSubLevel sub, boolean allowShell) {
        var plot = sub.getPlot();
        if (!hasBlocks(plot)) {
            if (!allowShell) return null;
            var center = massCenter(sub);
            if (center != null) return center;
            var p = plot.getCenterBlock();
            return new Vector3d(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
        }
        var center = massCenter(sub);
        if (center != null) return center;
        sub.buildMassTracker();
        sub.updateMergedMassData(1.0f);
        center = massCenter(sub);
        if (center != null) return center;
        var b = plot.getBoundingBox();
        return new Vector3d((b.minX() + (double) b.maxX() + 1) * 0.5,
                (b.minY() + (double) b.maxY() + 1) * 0.5, (b.minZ() + (double) b.maxZ() + 1) * 0.5);
    }

    static @Nullable SubLevelData snapshot(ServerSubLevel sub, List<UUID> dependencies) {
        if (sub.isRemoved()) return null;
        var center = rotationPoint(sub, false);
        if (center == null) return null;
        return toData(sub, dependencies, center);
    }

    public static SubLevelData toData(ServerSubLevel sub, List<UUID> dependencies) {
        return toData(sub, dependencies, rotationPoint(sub, true));
    }

    private static SubLevelData toData(ServerSubLevel sub, List<UUID> dependencies, Vector3dc center) {
        var filtered = new ArrayList<>(dependencies);
        filtered.remove(sub.getUniqueId());
        return new SubLevelData(sub.getUniqueId(), new BoundingBox3d(sub.boundingBox()), new Pose3d(sub.logicalPose()),
                filtered, serialize(sub, filtered, center));
    }

    private static CompoundTag serialize(ServerSubLevel sub, List<UUID> dependencies, Vector3dc center) {
        var pose = new Pose3d(sub.logicalPose());
        pose.position().set(sub.logicalPose().transformPosition(new Vector3d(center)));
        pose.rotationPoint().set(center);

        var tag = new CompoundTag();
        tag.putUUID("uuid", sub.getUniqueId());
        tag.put("plot", sub.getPlot().save());
        tag.put("pose", SableNBTUtils.writePose3d(pose));
        tag.put("world_bounds", SableNBTUtils.writeBoundingBox(sub.boundingBox()));
        var linear = new Vector3d();
        var angular = new Vector3d();
        if (readMotion(sub, linear, angular) && linear.isFinite() && angular.isFinite()) {
            if (linear.lengthSquared() > 0.1 * 0.1) tag.put("linear_velocity", SableNBTUtils.writeVector3d(linear));
            if (angular.lengthSquared() > Math.toRadians(1.0) * Math.toRadians(1.0)) tag.put("angular_velocity", SableNBTUtils.writeVector3d(angular));
        }
        if (sub.getName() != null) tag.putString("display_name", sub.getName());
        if (!dependencies.isEmpty()) putDependencies(tag, dependencies);
        if (sub.getUserDataTag() != null) tag.put("user_data", sub.getUserDataTag().copy());
        return tag;
    }

    static void putDependencies(CompoundTag tag, List<UUID> dependencies) {
        var list = new ListTag();
        for (var id : dependencies) list.add(NbtUtils.createUUID(id));
        tag.put("loading_dependencies", list);
    }

    private static boolean readMotion(ServerSubLevel sub, Vector3d linear, Vector3d angular) {
        var container = SubLevelContainer.getContainer(sub.getLevel());
        if (sub.isRemoved() || container == null) return false;
        var pipeline = container.physicsSystem().getPipeline();
        if (pipeline instanceof SafeMotionReader reader) return reader.sablebettertps$tryReadBodyMotion(sub, linear, angular);
        if (sub.getRuntimeId() < 0 || container.getSubLevel(sub.getUniqueId()) != sub) return false;
        try {
            pipeline.getLinearVelocity(sub, linear);
            pipeline.getAngularVelocity(sub, angular);
            return true;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            Sable.LOGGER.warn("Unavailable body motion for sub-level {}", sub.getUniqueId(), ex);
            return false;
        }
    }

    public static SubLevelData fromData(CompoundTag tag) {
        var dependencies = new ArrayList<UUID>();
        for (var entry : tag.getList("loading_dependencies", Tag.TAG_INT_ARRAY)) {
            dependencies.add(NbtUtils.loadUUID(entry));
        }
        if (!orderedBounds(tag)) throw new IllegalArgumentException("Invalid world_bounds");
        var raw = tag.getCompound("world_bounds");
        var bounds = SableNBTUtils.readBoundingBox(raw);
        var pose = SableNBTUtils.readPose3d(tag.getCompound("pose"));
        if (!validBounds(bounds, tag.getCompound("plot")) || !pose.position().isFinite()
                || Math.max(Math.abs(pose.position().x), Math.abs(pose.position().z)) > 30000000)
            throw new IllegalArgumentException("Invalid world_bounds or pose");
        return new SubLevelData(tag.getUUID("uuid"), bounds,
                pose, dependencies, tag);
    }

    private static boolean orderedBounds(CompoundTag tag) {
        if (!tag.contains("world_bounds")) return true;
        var raw = tag.getCompound("world_bounds");
        for (String axis : List.of("X", "Y", "Z")) {
            if (!raw.contains("min" + axis, Tag.TAG_ANY_NUMERIC) || !raw.contains("max" + axis, Tag.TAG_ANY_NUMERIC)
                    || !(raw.getDouble("min" + axis) <= raw.getDouble("max" + axis))) return false;
        }
        return true;
    }

    private static boolean validBounds(BoundingBox3d b, CompoundTag plot) {
        int log = plot.getInt("log_size");
        if (log < 0 || log > SubLevelContainer.DEFAULT_LOG_PLOT_SIZE) return false;
        // Rotation can project the full diagonal of a plot onto any world axis.
        double diameter = Math.hypot(Math.scalb(16.0, log) * Math.sqrt(2), 4096) + 2;
        return validAxis(b.minX, b.maxX, diameter) && validAxis(b.minY, b.maxY, diameter)
                && validAxis(b.minZ, b.maxZ, diameter);
    }

    private static boolean validAxis(double min, double max, double diameter) {
        return min >= -30000000 && max <= 30000000 && min <= max && max - min <= diameter;
    }

    public sealed interface LoadResult {
        default @Nullable ServerSubLevel subLevelOrNull() {
            return this instanceof Loaded loaded ? loaded.subLevel() : null;
        }
    }

    public record Loaded(ServerSubLevel subLevel) implements LoadResult {}
    public enum Rejected implements LoadResult { CONFIRMED_EMPTY, FAILED }

    public static LoadResult decodeAndInstantiate(ServerLevel level, SubLevelData data) {
        var tag = data.fullTag();
        var plot = tag.getCompound("plot");
        var container = SubLevelContainer.getContainer(level);
        if (container == null || !orderedBounds(tag) || !validBounds(data.bounds(), plot) || !tag.hasUUID("uuid") || !data.uuid().equals(tag.getUUID("uuid"))
                || !tag.contains("pose", Tag.TAG_COMPOUND) || !plot.contains("chunks", Tag.TAG_COMPOUND)
                || !plot.contains("plot_x", Tag.TAG_INT) || !plot.contains("plot_z", Tag.TAG_INT)
                || !plot.contains("log_size", Tag.TAG_INT) || plot.getInt("log_size") != container.getLogPlotSize()
                || plot.contains("data_version") && !plot.contains("data_version", Tag.TAG_INT)
                || plot.getInt("data_version") < 0 || plot.getInt("data_version") > 1) {
            Sable.LOGGER.error("Invalid plot metadata for sub-level {}", data.uuid());
            return Rejected.FAILED;
        }
        var chunks = plot.getCompound("chunks");
        for (String key : chunks.getAllKeys()) {
            try { Long.parseLong(key); }
            catch (NumberFormatException ex) {
                Sable.LOGGER.error("Invalid chunk {} in sub-level {}", key, data.uuid());
                return Rejected.FAILED;
            }
            if (!chunks.contains(key, Tag.TAG_COMPOUND)) {
                Sable.LOGGER.error("Invalid chunk {} in sub-level {}", key, data.uuid());
                return Rejected.FAILED;
            }
            var chunkTag = chunks.getCompound(key);
            if (!chunkTag.contains("sections", Tag.TAG_COMPOUND)) {
                Sable.LOGGER.error("Invalid chunk {} in sub-level {}", key, data.uuid());
                return Rejected.FAILED;
            }
            var sections = chunkTag.getCompound("sections");
            for (String y : sections.getAllKeys()) {
                try {
                    Integer.parseInt(y);
                    if (!sections.contains(y, Tag.TAG_COMPOUND)) throw new IllegalArgumentException("Invalid section tag");
                    var states = sections.getCompound(y).getCompound("block_states");
                    if (!states.contains("palette", Tag.TAG_LIST)) throw new IllegalArgumentException("Missing section palette");
                    var palette = states.getList("palette", Tag.TAG_COMPOUND);
                    if (palette.isEmpty() || palette.size() != ((ListTag) states.get("palette")).size())
                        throw new IllegalArgumentException("Invalid section palette");
                    for (int i = 0; i < palette.size(); i++)
                        BlockState.CODEC.parse(NbtOps.INSTANCE, palette.getCompound(i)).getOrThrow();
                } catch (RuntimeException ex) {
                    Sable.LOGGER.error("Invalid section {} in chunk {} of sub-level {}", y, key, data.uuid(), ex);
                    return Rejected.FAILED;
                }
            }
            if (chunkTag.contains("block_entities")) {
                if (!(chunkTag.get("block_entities") instanceof ListTag entities)
                        || !entities.isEmpty() && entities.getElementType() != Tag.TAG_COMPOUND) {
                    Sable.LOGGER.error("Invalid block_entities in chunk {} of sub-level {}", key, data.uuid());
                    return Rejected.FAILED;
                }
                var positions = new HashSet<BlockPos>();
                for (int i = 0; i < entities.size(); i++) {
                    var entity = entities.getCompound(i);
                    var pos = BlockEntity.getPosFromTag(entity);
                    if (!positions.add(pos) || !entity.contains("id", Tag.TAG_STRING)) {
                        Sable.LOGGER.error("Invalid block entity at {} in sub-level {}", pos, data.uuid());
                        return Rejected.FAILED;
                    }
                }
            }
        }
        var pose = SableNBTUtils.readPose3d(tag.getCompound("pose"));
        double norm = pose.orientation().lengthSquared();
        if (!pose.position().isFinite() || !pose.rotationPoint().isFinite() || !Double.isFinite(norm) || norm == 0
                || container.getSubLevel(data.uuid()) != null) {
            Sable.LOGGER.error("Invalid pose or duplicate UUID for sub-level {}", data.uuid());
            return Rejected.FAILED;
        }
        int x = plot.getInt("plot_x");
        int z = plot.getInt("plot_z");
        int side = 1 << container.getLogSideLength();
        if (x < 0 || x >= side || z < 0 || z >= side) return Rejected.FAILED;
        int index = container.getIndex(x, z);
        boolean reserved = container.getOccupancy().get(index);
        try {
            var sub = (ServerSubLevel) container.allocateSubLevel(data.uuid(), x, z, pose);
            sub.getPlot().load(plot);
            for (String key : chunks.getAllKeys()) {
                var chunkTag = chunks.getCompound(key);
                if (!chunkTag.contains("block_entities")) continue;
                var entities = chunkTag.getList("block_entities", Tag.TAG_COMPOUND);
                var chunk = sub.getPlot().getChunk(new ChunkPos(Long.parseLong(key)));
                for (int i = 0; i < entities.size(); i++) {
                    var entity = entities.getCompound(i);
                    var pos = BlockEntity.getPosFromTag(entity);
                    if (entity.getBoolean("keepPacked")) {
                        if (!entity.equals(chunk.getBlockEntityNbt(pos))) throw new IllegalArgumentException("Lost packed block entity at " + pos);
                    } else {
                        var typeId = ResourceLocation.tryParse(entity.getString("id"));
                        var type = typeId == null ? null : BuiltInRegistries.BLOCK_ENTITY_TYPE.get(typeId);
                        if (type == null || !type.isValid(chunk.getBlockState(pos))) continue;
                        var loaded = chunk.getBlockEntities().get(pos);
                        if (loaded == null || loaded.getType() != type) {
                            throw new IllegalArgumentException("Lost block entity at " + pos);
                        }
                    }
                }
            }
            if (!hasBlocks(sub.getPlot())) {
                container.removeSubLevel(sub, SubLevelRemovalReason.REMOVED);
                return Rejected.CONFIRMED_EMPTY;
            }
            var pipeline = container.physicsSystem().getPipeline();
            sub.logicalPose().set(pose);
            pipeline.teleport(sub, pose.position(), pose.orientation());
            sub.updateLastPose();
            var linear = SableNBTUtils.readVector3d(tag.getCompound("linear_velocity"));
            var angular = SableNBTUtils.readVector3d(tag.getCompound("angular_velocity"));
            if (linear.isFinite() && angular.isFinite() && (tag.contains("linear_velocity", Tag.TAG_COMPOUND)
                    || tag.contains("angular_velocity", Tag.TAG_COMPOUND))) {
                double retained = SableConfig.VELOCITY_RETAINED_ON_LOAD.getAsDouble();
                linear.mul(retained);
                angular.mul(retained);
                if (linear.isFinite() && angular.isFinite()) pipeline.addLinearAndAngularVelocity(sub, linear, angular);
            }
            if (tag.contains("display_name")) sub.setName(tag.getString("display_name"));
            if (tag.contains("user_data")) sub.setUserDataTag(tag.getCompound("user_data"));
            sub.updateBoundingBox();
            sub.forceUpdateGlobalBounds();
            return new Loaded(sub);
        } catch (Throwable ex) {
            try {
                // Allocation observers can fail after registration but before allocateSubLevel returns.
                var registered = container.getSubLevel(data.uuid());
                if (registered != null && registered == container.getSubLevel(x, z)) {
                    var info = container.getAllTickets().get(data.uuid());
                    var pointer = info == null ? null : info.getPointer();
                    try {
                        container.removeSubLevel(registered, SubLevelRemovalReason.UNLOADED);
                    } finally {
                        if (info != null) info.setPointer(pointer);
                        container.getOccupancy().set(index, reserved);
                        SubLevelOccupancySavedData.getOrLoad(level).setDirty();
                    }
                }
            } finally {
                if (ex instanceof VirtualMachineError || ex instanceof LinkageError) throw (Error) ex;
            }
            Sable.LOGGER.error("Failed to load sub-level {}, preserving its saved slot", data.uuid(), ex);
            return Rejected.FAILED;
        }
    }
}

package com.moepus.sablebettertps.migration.engine;

import java.util.HashMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/** Simulated's RopeStrandHolderBehavior format, without a runtime dependency on Simulated. */
final class SimulatedRopes {
    private SimulatedRopes() {}

    // A strand waiting for its chunks has no physics handle. Require both saved holders even then.
    static @Nullable BlockPos unpairedHolder(Stream<CompoundTag> blockEntities, Function<BlockPos, UUID> ownerAt) {
        var pending = new HashMap<UUID, CompoundTag>();
        var tags = blockEntities.iterator();
        while (tags.hasNext()) {
            var tag = tags.next();
            if (!tag.contains("OwnStrand", Tag.TAG_BYTE) || !tag.hasUUID("HasRopeAttached")) continue;
            UUID id = tag.getUUID("HasRopeAttached");
            var other = pending.remove(id);
            if (other == null) {
                pending.put(id, tag);
            } else if (!paired(id, tag, other, ownerAt)) {
                return BlockEntity.getPosFromTag(tag);
            }
        }
        return pending.isEmpty() ? null : BlockEntity.getPosFromTag(pending.values().iterator().next());
    }

    private static boolean paired(UUID id, CompoundTag a, CompoundTag b, Function<BlockPos, UUID> ownerAt) {
        boolean owns = a.getBoolean("OwnStrand");
        if (owns == b.getBoolean("OwnStrand")) return false;
        var strand = (owns ? a : b).getCompound("Strand");
        var attachments = strand.getList("attachments", Tag.TAG_COMPOUND);
        if (!id.toString().equals(strand.getString("uuid")) || attachments.size() != 2) return false;
        int start = "START".equals(attachments.getCompound(0).getString("point")) ? 0 : 1;
        return matches(attachments.getCompound(start), "START", owns ? a : b, ownerAt)
                && matches(attachments.getCompound(1 - start), "END", owns ? b : a, ownerAt);
    }

    private static boolean matches(CompoundTag attachment, String point, CompoundTag holder,
                                   Function<BlockPos, UUID> ownerAt) {
        BlockPos pos = BlockEntity.getPosFromTag(holder);
        UUID owner = ownerAt.apply(pos);
        int[] xyz = attachment.getIntArray("blockAttachment");
        return owner != null && owner.toString().equals(attachment.getString("subLevelID"))
                && point.equals(attachment.getString("point")) && xyz.length == 3
                && pos.getX() == xyz[0] && pos.getY() == xyz[1] && pos.getZ() == xyz[2];
    }

    record Transform(Vector3dc origin, Vector3dc target, Quaterniondc rotation) {
        // PlotNbtRemapper already translates blockAttachment. The path is in WORLD coordinates:
        // always read the original points, never a plot-shifted copy.
        void remap(CompoundTag original, CompoundTag translated) {
            if (!original.getBoolean("OwnStrand") || !original.hasUUID("HasRopeAttached")) return;
            var strand = original.getCompound("Strand");
            if (!original.getUUID("HasRopeAttached").toString().equals(strand.getString("uuid"))) return;
            var points = strand.getList("points", Tag.TAG_LIST);
            var result = translated.getCompound("Strand").getList("points", Tag.TAG_LIST);
            var v = new Vector3d();
            for (int i = 0; i < points.size(); i++) {
                var p = points.getList(i);
                if (p.size() != 3 || p.getElementType() != Tag.TAG_DOUBLE) {
                    throw new IllegalArgumentException("Invalid Simulated rope point");
                }
                v.set(p.getDouble(0), p.getDouble(1), p.getDouble(2)).sub(origin);
                rotation.transform(v).add(target);
                if (!v.isFinite()) throw new IllegalArgumentException("Non-finite Simulated rope point");
                var out = result.getList(i);
                out.set(0, DoubleTag.valueOf(v.x));
                out.set(1, DoubleTag.valueOf(v.y));
                out.set(2, DoubleTag.valueOf(v.z));
            }
        }
    }
}

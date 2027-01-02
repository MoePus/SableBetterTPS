package com.moepus.sablebettertps.migration.engine;

import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.migration.nbt.PlotNbtRemapper;
import java.util.UUID;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimulatedRopesTest {
    private final UUID rope = UUID.randomUUID();
    private final UUID ship = UUID.randomUUID();
    private final BlockPos a = new BlockPos(20_480_100, 80, 20_480_100);
    private final BlockPos b = a.offset(2048, 0, 0);

    @Test
    void inactiveStrandsRequireBothHoldersInEitherOrder() {
        var owner = owner(a.east(), ship);
        var peer = holder(a.east(), false);
        assertEquals(a, SimulatedRopes.unpairedHolder(Stream.of(owner), pos -> ship));
        assertEquals(a.east(), SimulatedRopes.unpairedHolder(Stream.of(peer), pos -> ship));
        assertNull(SimulatedRopes.unpairedHolder(Stream.of(owner, peer), pos -> ship));
        assertNull(SimulatedRopes.unpairedHolder(Stream.of(peer, owner), pos -> ship));
        assertNotNull(SimulatedRopes.unpairedHolder(Stream.of(owner, holder(b, false)), pos -> ship));
        var stale = owner(a.east(), UUID.randomUUID());
        assertNotNull(SimulatedRopes.unpairedHolder(Stream.of(stale, peer), pos -> ship));
    }

    @Test
    void plotAnchorsUseTheirOwnDeltasButWorldPointsRotateAroundTheRoot() {
        UUID child = UUID.randomUUID();
        var original = owner(b, child);
        assertNull(SimulatedRopes.unpairedHolder(Stream.of(original, holder(b, false)),
                pos -> pos.equals(a) ? ship : child));
        var translated = original.copy();
        var first = new PlotDelta(2, 4, 0);
        var second = new PlotDelta(-1, 0, 1);
        PlotNbtRemapper.remap(translated, (x, z) -> x == 0 ? first : second);
        var transform = new SimulatedRopes.Transform(new Vector3d(100, 80, 100),
                new Vector3d(3, 84, 6), new Quaterniond().rotationY(Math.PI / 2));
        transform.remap(original, translated);
        var strand = translated.getCompound("Strand");
        var attachments = strand.getList("attachments", Tag.TAG_COMPOUND);
        assertEquals(second.translate(b), readAnchor(attachments.getCompound(0)));
        assertEquals(first.translate(a), readAnchor(attachments.getCompound(1)));
        assertEquals(child.toString(), attachments.getCompound(0).getString("subLevelID"));
        assertEquals(rope, translated.getUUID("HasRopeAttached"));
        var path = strand.getList("points", Tag.TAG_LIST);
        assertEquals(point(3, 84, 6), path.getList(0));
        assertEquals(point(3, 83.5, 5), path.getList(1));
        assertEquals(point(101, 79.5, 100), original.getCompound("Strand").getList("points", Tag.TAG_LIST).getList(1));
    }

    private CompoundTag owner(BlockPos end, UUID other) {
        var owner = holder(a, true);
        var strand = new CompoundTag();
        strand.putString("uuid", rope.toString());
        var attachments = new ListTag();
        attachments.add(attachment("END", end, other));
        attachments.add(attachment("START", a, ship));
        strand.put("attachments", attachments);
        var points = new ListTag();
        points.add(point(100, 80, 100));
        points.add(point(101, 79.5, 100));
        strand.put("points", points);
        strand.putDouble("extension_goal", 1.0);
        owner.put("Strand", strand);
        return owner;
    }

    private CompoundTag holder(BlockPos pos, boolean owns) {
        var tag = new CompoundTag();
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        tag.putBoolean("OwnStrand", owns);
        tag.putUUID("HasRopeAttached", rope);
        return tag;
    }

    private static CompoundTag attachment(String point, BlockPos pos, UUID id) {
        var tag = new CompoundTag();
        tag.putString("point", point);
        tag.putString("subLevelID", id.toString());
        tag.put("blockAttachment", BlockPos.CODEC.encodeStart(NbtOps.INSTANCE, pos).getOrThrow());
        return tag;
    }

    private static BlockPos readAnchor(CompoundTag tag) {
        return BlockPos.CODEC.parse(NbtOps.INSTANCE, tag.get("blockAttachment")).getOrThrow();
    }

    private static ListTag point(double x, double y, double z) {
        var point = new ListTag();
        point.add(DoubleTag.valueOf(x));
        point.add(DoubleTag.valueOf(y));
        point.add(DoubleTag.valueOf(z));
        return point;
    }
}

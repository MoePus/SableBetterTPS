package com.moepus.sablebettertps.migration;

import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import com.moepus.sablebettertps.migration.math.PlotDeltaCalculator;
import com.moepus.sablebettertps.migration.nbt.PlotNbtRemapper;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PlotDeltaAndNbtTest {

    @Test
    void keepsVerticalOffsetZeroWhenWithinTargetMargin() {
        // Nether section range [0, 15], margin 2 -> safe range [2, 13]
        var result = PlotDeltaCalculator.calculate(1, 2, 4, 7, 5, 1, 0, 15, 2);
        var success = assertInstanceOf(PlotDeltaCalculator.Result.Success.class, result);
        assertEquals(new PlotDelta(4, 0, -1), success.delta());
        assertEquals(4 * 2048, success.delta().deltaBlockX());
        assertEquals(0, success.delta().deltaBlockY());
        assertEquals(-2048, success.delta().deltaBlockZ());
        assertEquals(4, success.targetMinSection());
        assertEquals(7, success.targetMaxSection());
    }

    @Test
    void centersThreeSectionStructureIntoNetherWhenOutOfBoundsOrNearEdge() {
        // 48-block (3-section) structure from Overworld negative Y [-2, 0] entering Nether [0, 15]
        // dstMinSec + (16 - 3) / 2 = 0 + 6 = 6 -> sections [6, 8] (blocks Y = 96..144)
        var outOfBounds = PlotDeltaCalculator.calculate(0, 0, -2, 0, 3, 2, 0, 15, 2);
        var s1 = assertInstanceOf(PlotDeltaCalculator.Result.Success.class, outOfBounds);
        assertEquals(new PlotDelta(3, 8, 2), s1.delta());
        assertEquals(6, s1.targetMinSection());
        assertEquals(8, s1.targetMaxSection());
        assertEquals(96, s1.targetMinSection() * PlotDelta.SECTION_BLOCK_HEIGHT);
        assertEquals(144, (s1.targetMaxSection() + 1) * PlotDelta.SECTION_BLOCK_HEIGHT);

        // Touching ceiling margin [13, 15] in Nether [0, 15] with margin 2 also centers to [6, 8]
        var nearCeiling = PlotDeltaCalculator.calculate(2, 4, 13, 15, 2, 4, 0, 15, 2);
        var s2 = assertInstanceOf(PlotDeltaCalculator.Result.Success.class, nearCeiling);
        assertEquals(new PlotDelta(0, -7, 0), s2.delta());
        assertEquals(6, s2.targetMinSection());
        assertEquals(8, s2.targetMaxSection());
    }

    @Test
    void allowsExactFullHeightAndRejectsHeightExceeded() {
        // Exact 16-section structure fits Nether [0, 15] at [0, 15]
        var exact = PlotDeltaCalculator.calculate(0, 0, -4, 11, 1, 1, 0, 15, 2);
        var success = assertInstanceOf(PlotDeltaCalculator.Result.Success.class, exact);
        assertEquals(new PlotDelta(1, 4, 1), success.delta());
        assertEquals(0, success.targetMinSection());
        assertEquals(15, success.targetMaxSection());

        // 17-section structure exceeds 16-section Nether
        var tooTall = PlotDeltaCalculator.calculate(0, 0, -4, 12, 1, 1, 0, 15, 2);
        var failure = assertInstanceOf(PlotDeltaCalculator.Result.HeightExceeded.class, tooTall);
        assertEquals(17, failure.requiredSections());
        assertEquals(16, failure.availableSections());
        assertFalse(failure.isSuccess());
        assertNull(failure.deltaOrNull());
    }

    @Test
    void plotDeltaTranslatesBlockPosAndPackedPos() {
        var delta = new PlotDelta(2, -3, 1);
        BlockPos src = new BlockPos(20_480_100, 80, 20_482_200);
        BlockPos expected = new BlockPos(20_480_100 + 4096, 80 - 48, 20_482_200 + 2048);
        assertEquals(expected, delta.translate(src));
        assertEquals(expected.asLong(), delta.translatePackedBlockPos(src.asLong()));
        assertEquals(src, delta.negate().translate(expected));
    }

    @Test
    void remapsPlotBlockPosRepresentationsAndPreservesNonPlotValues() {
        var delta = new PlotDelta(1, 2, -1); // (+2048, +32, -2048)
        int px = 20_482_100;
        int py = 64;
        int pz = 20_486_200;

        CompoundTag root = new CompoundTag();
        // int[3] in plot range vs outside plot range vs int[4] UUID
        root.putIntArray("TargetPos", new int[]{px, py, pz});
        root.putIntArray("WorldPos", new int[]{120, 64, -300});
        root.putIntArray("Owner", new int[]{px, py, pz, 999});

        // {X, Y, Z} and {x, y, z} compounds
        CompoundTag upper = new CompoundTag();
        upper.putInt("X", px);
        upper.putInt("Y", py);
        upper.putInt("Z", pz);
        root.put("UpperPos", upper);

        CompoundTag lower = new CompoundTag();
        lower.putInt("x", px + 5);
        lower.putInt("y", py + 1);
        lower.putInt("z", pz + 7);
        root.put("LowerPos", lower);

        CompoundTag worldTriple = new CompoundTag();
        worldTriple.putInt("X", 10);
        worldTriple.putInt("Y", 70);
        worldTriple.putInt("Z", 20);
        root.put("WorldTriple", worldTriple);

        // Packed long BlockPos in plot range vs excluded keys carrying identical bit pattern
        long packedPlot = BlockPos.asLong(px, py, pz);
        root.putLong("AnchorPos", packedPlot);
        root.putLong("UUIDMost", packedPlot);
        root.putLong("UUIDLeast", packedPlot);
        root.putLong("LootTableSeed", packedPlot);
        root.putLong("LastUpdateTime", packedPlot);
        root.putLong("NonPlotPos", BlockPos.asLong(100, 64, 200));

        assertTrue(PlotNbtRemapper.remap(root, delta));

        assertArrayEquals(new int[]{px + 2048, py + 32, pz - 2048}, root.getIntArray("TargetPos"));
        assertArrayEquals(new int[]{120, 64, -300}, root.getIntArray("WorldPos"));
        assertArrayEquals(new int[]{px, py, pz, 999}, root.getIntArray("Owner"));

        assertEquals(px + 2048, root.getCompound("UpperPos").getInt("X"));
        assertEquals(py + 32, root.getCompound("UpperPos").getInt("Y"));
        assertEquals(pz - 2048, root.getCompound("UpperPos").getInt("Z"));

        assertEquals(px + 5 + 2048, root.getCompound("LowerPos").getInt("x"));
        assertEquals(py + 1 + 32, root.getCompound("LowerPos").getInt("y"));
        assertEquals(pz + 7 - 2048, root.getCompound("LowerPos").getInt("z"));

        assertEquals(10, root.getCompound("WorldTriple").getInt("X"));
        assertEquals(70, root.getCompound("WorldTriple").getInt("Y"));
        assertEquals(20, root.getCompound("WorldTriple").getInt("Z"));

        assertEquals(BlockPos.asLong(px + 2048, py + 32, pz - 2048), root.getLong("AnchorPos"));
        assertEquals(packedPlot, root.getLong("UUIDMost"));
        assertEquals(packedPlot, root.getLong("UUIDLeast"));
        assertEquals(packedPlot, root.getLong("LootTableSeed"));
        assertEquals(packedPlot, root.getLong("LastUpdateTime"));
        assertEquals(BlockPos.asLong(100, 64, 200), root.getLong("NonPlotPos"));
    }

    @Test
    void remapsHangingEntityAndResidentDoubleBoundsWithoutTouchingLocalVectors() {
        var delta = new PlotDelta(2, -1, 1); // (+4096, -16, +2048)
        int px = 20_480_500;
        int py = 80;
        int pz = 20_484_600;

        // HangingEntity style: TileX/TileY/TileZ + Pos + Motion
        CompoundTag hanging = new CompoundTag();
        hanging.putInt("TileX", px);
        hanging.putInt("TileY", py);
        hanging.putInt("TileZ", pz);
        hanging.put("Pos", doubleList(px + 0.5, py + 0.5, pz + 0.5));
        hanging.put("Motion", doubleList(0.25, -0.1, 0.5));
        // Even if an excluded vector key held plot-magnitude values, it must not be touched
        hanging.put("Velocity", doubleList(px + 0.5, py + 0.5, pz + 0.5));

        // SuperGlueEntity style: From/To double lists + double AABB box + local offset vector
        CompoundTag glue = new CompoundTag();
        glue.put("From", doubleList(px + 1.0, py + 2.0, pz + 3.0));
        glue.put("To", doubleList(px + 5.0, py + 6.0, pz + 7.0));
        glue.put("Bounds", doubleList(px + 1.0, py + 2.0, pz + 3.0, px + 5.0, py + 6.0, pz + 7.0));
        glue.putDouble("minX", px + 1.0);
        glue.putDouble("minY", py + 2.0);
        glue.putDouble("minZ", pz + 3.0);
        glue.putDouble("maxX", px + 5.0);
        glue.putDouble("maxY", py + 6.0);
        glue.putDouble("maxZ", pz + 7.0);
        glue.put("LocalOffset", doubleList(1.5, -2.25, 3.75));
        glue.put("PartialPlotVector", doubleList(px + 0.5, 64.0, 12.0));

        CompoundTag root = new CompoundTag();
        root.put("Hanging", hanging);
        root.put("Glue", glue);

        assertTrue(PlotNbtRemapper.remap(root, delta));

        assertEquals(px + 4096, hanging.getInt("TileX"));
        assertEquals(py - 16, hanging.getInt("TileY"));
        assertEquals(pz + 2048, hanging.getInt("TileZ"));
        assertDoubleListEquals(hanging.getList("Pos", ListTag.TAG_DOUBLE), px + 4096.5, py - 15.5, pz + 2048.5);
        assertDoubleListEquals(hanging.getList("Motion", ListTag.TAG_DOUBLE), 0.25, -0.1, 0.5);
        assertDoubleListEquals(hanging.getList("Velocity", ListTag.TAG_DOUBLE), px + 0.5, py + 0.5, pz + 0.5);

        assertDoubleListEquals(glue.getList("From", ListTag.TAG_DOUBLE), px + 4097.0, py - 14.0, pz + 2051.0);
        assertDoubleListEquals(glue.getList("To", ListTag.TAG_DOUBLE), px + 4101.0, py - 10.0, pz + 2055.0);
        assertDoubleListEquals(
                glue.getList("Bounds", ListTag.TAG_DOUBLE),
                px + 4097.0, py - 14.0, pz + 2051.0,
                px + 4101.0, py - 10.0, pz + 2055.0
        );
        assertEquals(px + 4097.0, glue.getDouble("minX"));
        assertEquals(py - 14.0, glue.getDouble("minY"));
        assertEquals(pz + 2051.0, glue.getDouble("minZ"));
        assertEquals(px + 4101.0, glue.getDouble("maxX"));
        assertEquals(py - 10.0, glue.getDouble("maxY"));
        assertEquals(pz + 2055.0, glue.getDouble("maxZ"));

        // Local vectors remain untouched
        assertDoubleListEquals(glue.getList("LocalOffset", ListTag.TAG_DOUBLE), 1.5, -2.25, 3.75);
        assertDoubleListEquals(glue.getList("PartialPlotVector", ListTag.TAG_DOUBLE), px + 0.5, 64.0, 12.0);
    }

    @Test
    void remapsContainerItemCustomDataInSerializedBlockEntityNbt() {
        var delta = new PlotDelta(1, 1, 1); // (+2048, +16, +2048)
        int px = 20_480_010;
        int py = 40;
        int pz = 20_480_020;

        CompoundTag customData = new CompoundTag();
        customData.putIntArray("LinkedController", new int[]{px, py, pz});
        customData.putLong("BoundPos", BlockPos.asLong(px + 3, py, pz + 4));
        customData.putLong("ItemSeed", BlockPos.asLong(px + 3, py, pz + 4));
        customData.put("LocalDelta", doubleList(0.0, 1.0, 0.0));

        CompoundTag components = new CompoundTag();
        components.put("minecraft:custom_data", customData);

        CompoundTag itemEntry = new CompoundTag();
        itemEntry.putString("id", "minecraft:compass");
        itemEntry.putByte("count", (byte) 1);
        itemEntry.put("components", components);

        ListTag items = new ListTag();
        items.add(itemEntry);

        CompoundTag chestBe = new CompoundTag();
        chestBe.putString("id", "minecraft:chest");
        chestBe.putInt("x", px);
        chestBe.putInt("y", py);
        chestBe.putInt("z", pz);
        chestBe.put("Items", items);

        assertTrue(PlotNbtRemapper.remap(chestBe, delta));

        assertEquals(px + 2048, chestBe.getInt("x"));
        assertEquals(py + 16, chestBe.getInt("y"));
        assertEquals(pz + 2048, chestBe.getInt("z"));

        CompoundTag remappedCustom = chestBe.getList("Items", ListTag.TAG_COMPOUND)
                .getCompound(0)
                .getCompound("components")
                .getCompound("minecraft:custom_data");
        assertArrayEquals(new int[]{px + 2048, py + 16, pz + 2048}, remappedCustom.getIntArray("LinkedController"));
        assertEquals(BlockPos.asLong(px + 2051, py + 16, pz + 2052), remappedCustom.getLong("BoundPos"));
        assertEquals(BlockPos.asLong(px + 3, py, pz + 4), remappedCustom.getLong("ItemSeed"));
        assertDoubleListEquals(remappedCustom.getList("LocalDelta", ListTag.TAG_DOUBLE), 0.0, 1.0, 0.0);

        // Zero delta is a strict no-op
        assertFalse(PlotNbtRemapper.remap(chestBe, PlotDelta.ZERO));
    }

    @Test
    void remapsListsOfIntArraysAndPackedLongs() {
        var delta = new PlotDelta(-1, 0, 2); // (-2048, 0, +4096)
        int px = 20_484_000;
        int py = 12;
        int pz = 20_480_100;

        ListTag posArrayList = new ListTag();
        posArrayList.add(new IntArrayTag(new int[]{px, py, pz}));
        posArrayList.add(new IntArrayTag(new int[]{5, 10, 15}));

        ListTag packedList = new ListTag();
        packedList.add(LongTag.valueOf(BlockPos.asLong(px + 1, py + 2, pz + 3)));

        CompoundTag root = new CompoundTag();
        root.put("Waypoints", posArrayList);
        root.put("PackedNodes", packedList);

        assertTrue(PlotNbtRemapper.remap(root, delta));

        assertArrayEquals(
                new int[]{px - 2048, py, pz + 4096},
                ((IntArrayTag) root.getList("Waypoints", ListTag.TAG_INT_ARRAY).get(0)).getAsIntArray()
        );
        assertArrayEquals(
                new int[]{5, 10, 15},
                ((IntArrayTag) root.getList("Waypoints", ListTag.TAG_INT_ARRAY).get(1)).getAsIntArray()
        );
        assertEquals(
                BlockPos.asLong(px + 1 - 2048, py + 2, pz + 3 + 4096),
                ((LongTag) root.getList("PackedNodes", ListTag.TAG_LONG).get(0)).getAsLong()
        );
    }

    @Test
    void enforcesPlotIntervalBoundariesStrictly() {
        var delta = new PlotDelta(1, 0, 1);
        CompoundTag root = new CompoundTag();
        root.putIntArray("MinInclusive", new int[]{PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK});
        root.putIntArray("MaxInclusive", new int[]{PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE - 1, 0, PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE - 1});
        root.putIntArray("BelowMin", new int[]{PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK - 1, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK});
        root.putIntArray("AtMaxExclusive", new int[]{PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK});

        assertTrue(PlotNbtRemapper.remap(root, delta));

        assertArrayEquals(
                new int[]{PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK + 2048, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK + 2048},
                root.getIntArray("MinInclusive")
        );
        assertArrayEquals(
                new int[]{PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE - 1 + 2048, 0, PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE - 1 + 2048},
                root.getIntArray("MaxInclusive")
        );
        assertArrayEquals(
                new int[]{PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK - 1, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK},
                root.getIntArray("BelowMin")
        );
        assertArrayEquals(
                new int[]{PlotNbtRemapper.DEFAULT_PLOT_MAX_BLOCK_EXCLUSIVE, 0, PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK},
                root.getIntArray("AtMaxExclusive")
        );
    }

    @Test
    void remapsLongArrayTagAndListsOfLongArraysWhileRespectingExcludedKeys() {
        var delta = new PlotDelta(2, 1, -1); // (+4096, +16, -2048)
        int px = 20_482_100;
        int py = 50;
        int pz = 20_486_200;

        long p1 = BlockPos.asLong(px, py, pz);
        long p2 = BlockPos.asLong(px + 10, py + 2, pz + 20);
        long nonPlot = BlockPos.asLong(12, 64, -34);

        CompoundTag root = new CompoundTag();
        root.putLongArray("Partners", new long[]{p1, nonPlot, p2});
        root.putLongArray("UUIDHistory", new long[]{p1, p2});
        root.putLongArray("SeedTable", new long[]{p1});

        ListTag groups = new ListTag();
        groups.add(new LongArrayTag(new long[]{p1, p2}));
        root.put("PartnerGroups", groups);

        assertTrue(PlotNbtRemapper.remap(root, delta));

        assertArrayEquals(
                new long[]{
                        BlockPos.asLong(px + 4096, py + 16, pz - 2048),
                        nonPlot,
                        BlockPos.asLong(px + 10 + 4096, py + 2 + 16, pz + 20 - 2048)
                },
                root.getLongArray("Partners")
        );
        assertArrayEquals(new long[]{p1, p2}, root.getLongArray("UUIDHistory"));
        assertArrayEquals(new long[]{p1}, root.getLongArray("SeedTable"));
        assertArrayEquals(
                new long[]{
                        BlockPos.asLong(px + 4096, py + 16, pz - 2048),
                        BlockPos.asLong(px + 10 + 4096, py + 2 + 16, pz + 20 - 2048)
                },
                ((LongArrayTag) root.getList("PartnerGroups", ListTag.TAG_LONG_ARRAY).get(0)).getAsLongArray()
        );
    }

    @Test
    void remapsMultiSubLevelGroupBySourcePlotLookupWithoutCorruptingUnrelatedPlots() {
        // Ship A at relative plot (0, 0) -> deltaA = (+3, +1, +2)
        // Turret B at relative plot (1, 0) -> deltaB = (+5, -1, +4)
        // Unrelated Ship C at relative plot (2, 0) -> not in lookup (must stay untouched)
        var deltaA = new PlotDelta(3, 1, 2);
        var deltaB = new PlotDelta(5, -1, 4);
        PlotNbtRemapper.PlotLookup lookup = (relX, relZ) -> {
            if (relX == 0 && relZ == 0) {
                return deltaA;
            }
            if (relX == 1 && relZ == 0) {
                return deltaB;
            }
            return null;
        };

        int base = PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK;
        int ax = base + 100, ay = 64, az = base + 200;             // plot (0, 0)
        int bx = base + 2048 + 50, by = 72, bz = base + 300;       // plot (1, 0)
        int cx = base + 4096 + 75, cy = 80, cz = base + 400;       // plot (2, 0)

        CompoundTag shipANbt = new CompoundTag();
        shipANbt.putInt("x", ax);
        shipANbt.putInt("y", ay);
        shipANbt.putInt("z", az);
        shipANbt.putIntArray("TurretRef", new int[]{bx, by, bz});
        shipANbt.putIntArray("UnrelatedRemote", new int[]{cx, cy, cz});
        shipANbt.putLongArray("Partners", new long[]{
                BlockPos.asLong(ax, ay, az),
                BlockPos.asLong(bx, by, bz),
                BlockPos.asLong(cx, cy, cz)
        });
        shipANbt.put("TurretAnchorPos", doubleList(bx + 0.5, by + 0.5, bz + 0.5));
        shipANbt.put("UnrelatedPos", doubleList(cx + 0.5, cy + 0.5, cz + 0.5));

        CompoundTag customData = new CompoundTag();
        customData.putLong("LinkedTurret", BlockPos.asLong(bx, by, bz));
        customData.putLong("LinkedOtherShip", BlockPos.asLong(cx, cy, cz));
        shipANbt.put("minecraft:custom_data", customData);

        assertTrue(PlotNbtRemapper.remap(shipANbt, lookup));

        // Own coordinates shifted by deltaA
        assertEquals(ax + deltaA.deltaBlockX(), shipANbt.getInt("x"));
        assertEquals(ay + deltaA.deltaBlockY(), shipANbt.getInt("y"));
        assertEquals(az + deltaA.deltaBlockZ(), shipANbt.getInt("z"));

        // Turret B reference shifted by deltaB (not deltaA!)
        assertArrayEquals(
                new int[]{bx + deltaB.deltaBlockX(), by + deltaB.deltaBlockY(), bz + deltaB.deltaBlockZ()},
                shipANbt.getIntArray("TurretRef")
        );
        assertDoubleListEquals(
                shipANbt.getList("TurretAnchorPos", ListTag.TAG_DOUBLE),
                bx + deltaB.deltaBlockX() + 0.5,
                by + deltaB.deltaBlockY() + 0.5,
                bz + deltaB.deltaBlockZ() + 0.5
        );

        // Partners array translated element-by-element using each element's own plot delta
        assertArrayEquals(
                new long[]{
                        BlockPos.asLong(ax + deltaA.deltaBlockX(), ay + deltaA.deltaBlockY(), az + deltaA.deltaBlockZ()),
                        BlockPos.asLong(bx + deltaB.deltaBlockX(), by + deltaB.deltaBlockY(), bz + deltaB.deltaBlockZ()),
                        BlockPos.asLong(cx, cy, cz)
                },
                shipANbt.getLongArray("Partners")
        );

        // Unrelated Ship C references completely untouched
        assertArrayEquals(new int[]{cx, cy, cz}, shipANbt.getIntArray("UnrelatedRemote"));
        assertDoubleListEquals(shipANbt.getList("UnrelatedPos", ListTag.TAG_DOUBLE), cx + 0.5, cy + 0.5, cz + 0.5);

        // Nested custom_data follows the same per-plot resolution
        CompoundTag remappedCustom = shipANbt.getCompound("minecraft:custom_data");
        assertEquals(
                BlockPos.asLong(bx + deltaB.deltaBlockX(), by + deltaB.deltaBlockY(), bz + deltaB.deltaBlockZ()),
                remappedCustom.getLong("LinkedTurret")
        );
        assertEquals(BlockPos.asLong(cx, cy, cz), remappedCustom.getLong("LinkedOtherShip"));
    }

    @Test
    void remapsBlockEntityDataAndBundleContentsOnLiveItemStacks() {
        if (net.neoforged.fml.loading.LoadingModList.get() == null) {
            net.neoforged.fml.loading.LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        var deltaA = new PlotDelta(2, 1, -1); // (+4096, +16, -2048)
        var deltaB = new PlotDelta(4, -2, 3); // (+8192, -32, +6144)
        PlotNbtRemapper.PlotLookup lookup = (relX, relZ) -> {
            if (relX == 0 && relZ == 0) {
                return deltaA;
            }
            if (relX == 1 && relZ == 0) {
                return deltaB;
            }
            return null;
        };

        int base = PlotNbtRemapper.DEFAULT_PLOT_MIN_BLOCK;
        int ax = base + 32, ay = 64, az = base + 48;          // plot (0, 0)
        int bx = base + 2048 + 16, by = 80, bz = base + 64;   // plot (1, 0)
        int cx = base + 4096 + 8, cy = 70, cz = base + 96;    // plot (2, 0) - unrelated

        // ItemStack with BLOCK_ENTITY_DATA (e.g. Ctrl+Pick-Block or packaged machine)
        ItemStack chestItem = new ItemStack(Items.CHEST);
        CompoundTag beData = new CompoundTag();
        beData.putString("id", "minecraft:chest");
        beData.putIntArray("TargetPos", new int[]{ax, ay, az});
        beData.putLong("UnrelatedPos", BlockPos.asLong(cx, cy, cz));
        chestItem.set(DataComponents.BLOCK_ENTITY_DATA, CustomData.of(beData));

        assertTrue(PlotNbtRemapper.remap(chestItem, lookup));
        CompoundTag updatedBeData = chestItem.get(DataComponents.BLOCK_ENTITY_DATA).copyTag();
        assertArrayEquals(
                new int[]{ax + deltaA.deltaBlockX(), ay + deltaA.deltaBlockY(), az + deltaA.deltaBlockZ()},
                updatedBeData.getIntArray("TargetPos")
        );
        assertEquals(BlockPos.asLong(cx, cy, cz), updatedBeData.getLong("UnrelatedPos"));

        // ItemStack with BUNDLE_CONTENTS holding both a CUSTOM_DATA item and a BLOCK_ENTITY_DATA item
        ItemStack compass = new ItemStack(Items.COMPASS);
        CompoundTag compassCustom = new CompoundTag();
        compassCustom.putIntArray("TurretLink", new int[]{bx, by, bz});
        compass.set(DataComponents.CUSTOM_DATA, CustomData.of(compassCustom));

        ItemStack plainStick = new ItemStack(Items.STICK);

        ItemStack bundle = new ItemStack(Items.BUNDLE);
        bundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(List.of(compass, plainStick)));

        assertTrue(PlotNbtRemapper.remap(bundle, lookup));
        BundleContents updatedBundle = bundle.get(DataComponents.BUNDLE_CONTENTS);
        assertNotNull(updatedBundle);
        assertEquals(2, updatedBundle.size());
        ItemStack remappedCompass = updatedBundle.getItemUnsafe(0);
        assertArrayEquals(
                new int[]{bx + deltaB.deltaBlockX(), by + deltaB.deltaBlockY(), bz + deltaB.deltaBlockZ()},
                remappedCompass.get(DataComponents.CUSTOM_DATA).copyTag().getIntArray("TurretLink")
        );

        // Bundle containing only non-plot items returns false (no dirty mark)
        ItemStack untouchedBundle = new ItemStack(Items.BUNDLE);
        untouchedBundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(List.of(new ItemStack(Items.STICK))));
        assertFalse(PlotNbtRemapper.remap(untouchedBundle, lookup));
    }

    private static ListTag doubleList(double... values) {
        ListTag list = new ListTag();
        for (double v : values) {
            list.add(DoubleTag.valueOf(v));
        }
        return list;
    }

    private static void assertDoubleListEquals(ListTag list, double... expected) {
        assertEquals(expected.length, list.size());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], list.getDouble(i), 1e-9);
        }
    }
}

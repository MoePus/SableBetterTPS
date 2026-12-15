package com.moepus.sablebettertps.migration.vault;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import org.jetbrains.annotations.Nullable;

/**
 * Binary codec for vaulted structure archives.
 *
 * <p>Wire format:
 * <pre>
 *   [4 bytes]  magic (0x53425641 = "SBVA")
 *   [4 bytes]  version (1)
 *   [32 bytes] SHA-256(version || payloadLength || payload)
 *   [4 bytes]  payloadLength
 *   [N bytes]  GZIP-compressed NBT root compound
 * </pre>
 *
 * <p>Each archived sub-level stores its {@link ArchivedPlotOrigin} {@code (plotX, minSectionY, plotZ)}
 * and keys chunk sections by absolute world {@code sectionY} so unpacking into any target dimension
 * uses uniform plot-delta translation.
 */
public final class StructureArchiveCodec {
    public static final int MAGIC = 0x53425641;
    public static final int FORMAT_VERSION = 1;
    private static final int SHA256_BYTES = 32;
    private static final int HEADER_BYTES = 4 + 4 + SHA256_BYTES + 4;

    private StructureArchiveCodec() {}

    public static final class ArchiveCorruptedException extends IOException {
        public ArchiveCorruptedException(String message) {
            super(message);
        }

        public ArchiveCorruptedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record ArchivedPlotOrigin(int plotX, int minSectionY, int plotZ) {}

    public record ArchivedChunk(
            int localChunkX,
            int localChunkZ,
            Map<Integer, CompoundTag> sectionsByAbsY,
            List<CompoundTag> blockEntities,
            List<CompoundTag> blockTicks,
            List<CompoundTag> fluidTicks
    ) {
        public ArchivedChunk {
            Objects.requireNonNull(sectionsByAbsY, "sectionsByAbsY");
            Objects.requireNonNull(blockEntities, "blockEntities");
            Objects.requireNonNull(blockTicks, "blockTicks");
            Objects.requireNonNull(fluidTicks, "fluidTicks");
            var sorted = new TreeMap<Integer, CompoundTag>();
            for (var entry : sectionsByAbsY.entrySet()) {
                sorted.put(Objects.requireNonNull(entry.getKey(), "sectionY"),
                        Objects.requireNonNull(entry.getValue(), "sectionTag").copy());
            }
            sectionsByAbsY = Collections.unmodifiableMap(sorted);
            blockEntities = copyTagList(blockEntities);
            blockTicks = copyTagList(blockTicks);
            fluidTicks = copyTagList(fluidTicks);
        }
    }

    public record ArchivedSubLevel(
            UUID subLevelUuid,
            ArchivedPlotOrigin archivedPlotOrigin,
            int maxSectionY,
            int blockCount,
            @Nullable String displayName,
            CompoundTag poseTag,
            CompoundTag localBoundsTag,
            @Nullable CompoundTag linearVelocityTag,
            @Nullable CompoundTag angularVelocityTag,
            @Nullable CompoundTag userDataTag,
            List<UUID> explicitConnectedUuids,
            List<ArchivedChunk> chunks,
            List<CompoundTag> plotEntities,
            CompoundTag modData
    ) {
        public ArchivedSubLevel {
            Objects.requireNonNull(subLevelUuid, "subLevelUuid");
            Objects.requireNonNull(archivedPlotOrigin, "archivedPlotOrigin");
            if (maxSectionY < archivedPlotOrigin.minSectionY()) {
                throw new IllegalArgumentException(
                        "maxSectionY (" + maxSectionY + ") < minSectionY (" + archivedPlotOrigin.minSectionY() + ")");
            }
            if (blockCount < 0) {
                throw new IllegalArgumentException("blockCount must be non-negative");
            }
            poseTag = Objects.requireNonNull(poseTag, "poseTag").copy();
            localBoundsTag = Objects.requireNonNull(localBoundsTag, "localBoundsTag").copy();
            linearVelocityTag = linearVelocityTag == null ? null : linearVelocityTag.copy();
            angularVelocityTag = angularVelocityTag == null ? null : angularVelocityTag.copy();
            userDataTag = userDataTag == null ? null : userDataTag.copy();
            explicitConnectedUuids = List.copyOf(Objects.requireNonNull(explicitConnectedUuids, "explicitConnectedUuids"));
            chunks = List.copyOf(Objects.requireNonNull(chunks, "chunks"));
            plotEntities = copyTagList(Objects.requireNonNull(plotEntities, "plotEntities"));
            modData = modData == null ? new CompoundTag() : modData.copy();
        }

        public int sectionSpan() {
            return maxSectionY - archivedPlotOrigin.minSectionY() + 1;
        }
    }

    public record StructureArchive(
            UUID archiveId,
            UUID rootSubLevelUuid,
            long createdEpochMillis,
            @Nullable String displayName,
            int totalBlockCount,
            @Nullable String sourceDimension,
            List<ArchivedSubLevel> subLevels
    ) {
        public StructureArchive {
            Objects.requireNonNull(archiveId, "archiveId");
            Objects.requireNonNull(rootSubLevelUuid, "rootSubLevelUuid");
            if (totalBlockCount < 0) {
                throw new IllegalArgumentException("totalBlockCount must be non-negative");
            }
            Objects.requireNonNull(subLevels, "subLevels");
            if (subLevels.isEmpty()) {
                throw new IllegalArgumentException("subLevels must not be empty");
            }
            subLevels = List.copyOf(subLevels);
        }

        public List<UUID> subLevelUuids() {
            var ids = new ArrayList<UUID>(subLevels.size());
            for (ArchivedSubLevel sub : subLevels) {
                ids.add(sub.subLevelUuid());
            }
            return Collections.unmodifiableList(ids);
        }
    }

    public static byte[] encode(StructureArchive archive) throws IOException {
        Objects.requireNonNull(archive, "archive");
        CompoundTag root = toNbt(archive);
        byte[] payload = compressNbt(root);
        byte[] digest = VaultFileOps.sha256(FORMAT_VERSION, payload);

        var outBytes = new ByteArrayOutputStream(HEADER_BYTES + payload.length);
        try (var out = new DataOutputStream(outBytes)) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.write(digest);
            out.writeInt(payload.length);
            out.write(payload);
        }
        return outBytes.toByteArray();
    }

    public static StructureArchive decode(byte[] raw) throws IOException {
        Objects.requireNonNull(raw, "raw");
        if (raw.length < HEADER_BYTES) {
            throw new ArchiveCorruptedException("Truncated archive header: " + raw.length + " bytes");
        }
        int magic;
        int version;
        byte[] storedDigest = new byte[SHA256_BYTES];
        int payloadLength;
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            magic = in.readInt();
            version = in.readInt();
            in.readFully(storedDigest);
            payloadLength = in.readInt();
        } catch (EOFException ex) {
            throw new ArchiveCorruptedException("Unexpected EOF while reading archive header", ex);
        }

        if (magic != MAGIC) {
            throw new ArchiveCorruptedException("Invalid archive magic: 0x" + Integer.toHexString(magic));
        }
        if (version != FORMAT_VERSION) {
            throw new ArchiveCorruptedException("Unsupported archive version: " + version);
        }
        if (payloadLength < 0 || raw.length - HEADER_BYTES != payloadLength) {
            throw new ArchiveCorruptedException(
                    "Archive payload length mismatch: header=" + payloadLength + ", actual=" + (raw.length - HEADER_BYTES));
        }

        byte[] payload = new byte[payloadLength];
        System.arraycopy(raw, HEADER_BYTES, payload, 0, payloadLength);
        byte[] actualDigest = VaultFileOps.sha256(version, payload);
        if (!MessageDigest.isEqual(storedDigest, actualDigest)) {
            throw new ArchiveCorruptedException("Archive SHA-256 checksum mismatch");
        }

        CompoundTag root;
        try {
            root = decompressNbt(payload);
        } catch (IOException | RuntimeException ex) {
            throw new ArchiveCorruptedException("Failed to decompress archive NBT payload", ex);
        }

        try {
            return fromNbt(root);
        } catch (RuntimeException ex) {
            throw new ArchiveCorruptedException("Invalid archive NBT structure: " + ex.getMessage(), ex);
        }
    }

    private static byte[] compressNbt(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes);
             var data = new DataOutputStream(gzip)) {
            NbtIo.write(tag, data);
        }
        return bytes.toByteArray();
    }

    private static CompoundTag decompressNbt(byte[] payload) throws IOException {
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(payload));
             var data = new DataInputStream(gzip)) {
            CompoundTag tag = NbtIo.read(data);
            if (data.read() != -1) {
                throw new ArchiveCorruptedException("Trailing data after archive NBT payload");
            }
            return tag;
        }
    }

    private static CompoundTag toNbt(StructureArchive archive) {
        var root = new CompoundTag();
        root.putUUID("archive_id", archive.archiveId());
        root.putUUID("root_sub_level_uuid", archive.rootSubLevelUuid());
        root.putLong("created_epoch_millis", archive.createdEpochMillis());
        if (archive.displayName() != null) {
            root.putString("display_name", archive.displayName());
        }
        root.putInt("total_block_count", archive.totalBlockCount());
        if (archive.sourceDimension() != null) {
            root.putString("source_dimension", archive.sourceDimension());
        }

        var subList = new ListTag();
        for (ArchivedSubLevel sub : archive.subLevels()) {
            subList.add(subLevelToNbt(sub));
        }
        root.put("sub_levels", subList);
        return root;
    }

    private static CompoundTag subLevelToNbt(ArchivedSubLevel sub) {
        var tag = new CompoundTag();
        tag.putUUID("uuid", sub.subLevelUuid());

        var origin = new CompoundTag();
        origin.putInt("plot_x", sub.archivedPlotOrigin().plotX());
        origin.putInt("min_section_y", sub.archivedPlotOrigin().minSectionY());
        origin.putInt("plot_z", sub.archivedPlotOrigin().plotZ());
        tag.put("archived_plot_origin", origin);

        tag.putInt("max_section_y", sub.maxSectionY());
        tag.putInt("block_count", sub.blockCount());
        if (sub.displayName() != null) {
            tag.putString("display_name", sub.displayName());
        }
        tag.put("pose", sub.poseTag().copy());
        tag.put("local_bounds", sub.localBoundsTag().copy());
        if (sub.linearVelocityTag() != null) {
            tag.put("linear_velocity", sub.linearVelocityTag().copy());
        }
        if (sub.angularVelocityTag() != null) {
            tag.put("angular_velocity", sub.angularVelocityTag().copy());
        }
        if (sub.userDataTag() != null) {
            tag.put("user_data", sub.userDataTag().copy());
        }

        if (!sub.explicitConnectedUuids().isEmpty()) {
            var connList = new ListTag();
            for (UUID id : sub.explicitConnectedUuids()) {
                connList.add(NbtUtils.createUUID(id));
            }
            tag.put("explicit_connected_uuids", connList);
        }

        var chunkList = new ListTag();
        for (ArchivedChunk chunk : sub.chunks()) {
            chunkList.add(chunkToNbt(chunk));
        }
        tag.put("chunks", chunkList);

        if (!sub.plotEntities().isEmpty()) {
            tag.put("plot_entities", toCompoundListTag(sub.plotEntities()));
        }
        if (!sub.modData().isEmpty()) {
            tag.put("mod_data", sub.modData().copy());
        }
        return tag;
    }

    private static CompoundTag chunkToNbt(ArchivedChunk chunk) {
        var tag = new CompoundTag();
        tag.putInt("local_chunk_x", chunk.localChunkX());
        tag.putInt("local_chunk_z", chunk.localChunkZ());

        var sectionsTag = new CompoundTag();
        for (var entry : chunk.sectionsByAbsY().entrySet()) {
            sectionsTag.put(Integer.toString(entry.getKey()), entry.getValue().copy());
        }
        tag.put("sections", sectionsTag);

        if (!chunk.blockEntities().isEmpty()) {
            tag.put("block_entities", toCompoundListTag(chunk.blockEntities()));
        }
        if (!chunk.blockTicks().isEmpty()) {
            tag.put("block_ticks", toCompoundListTag(chunk.blockTicks()));
        }
        if (!chunk.fluidTicks().isEmpty()) {
            tag.put("fluid_ticks", toCompoundListTag(chunk.fluidTicks()));
        }
        return tag;
    }

    private static StructureArchive fromNbt(CompoundTag root) {
        if (!root.hasUUID("archive_id") || !root.hasUUID("root_sub_level_uuid")) {
            throw new IllegalArgumentException("Missing archive_id or root_sub_level_uuid");
        }
        UUID archiveId = root.getUUID("archive_id");
        UUID rootSubLevelUuid = root.getUUID("root_sub_level_uuid");
        long createdEpochMillis = root.getLong("created_epoch_millis");
        String displayName = root.contains("display_name", Tag.TAG_STRING) ? root.getString("display_name") : null;
        int totalBlockCount = root.getInt("total_block_count");
        String sourceDimension = root.contains("source_dimension", Tag.TAG_STRING) ? root.getString("source_dimension") : null;

        if (!root.contains("sub_levels", Tag.TAG_LIST)) {
            throw new IllegalArgumentException("Missing sub_levels list");
        }
        ListTag subList = root.getList("sub_levels", Tag.TAG_COMPOUND);
        if (subList.isEmpty()) {
            throw new IllegalArgumentException("Empty sub_levels list");
        }
        var subLevels = new ArrayList<ArchivedSubLevel>(subList.size());
        for (int i = 0; i < subList.size(); i++) {
            subLevels.add(subLevelFromNbt(subList.getCompound(i)));
        }

        return new StructureArchive(
                archiveId,
                rootSubLevelUuid,
                createdEpochMillis,
                displayName,
                totalBlockCount,
                sourceDimension,
                subLevels
        );
    }

    private static ArchivedSubLevel subLevelFromNbt(CompoundTag tag) {
        if (!tag.hasUUID("uuid")) {
            throw new IllegalArgumentException("Missing sub-level uuid");
        }
        if (!tag.contains("archived_plot_origin", Tag.TAG_COMPOUND)) {
            throw new IllegalArgumentException("Missing archived_plot_origin");
        }
        CompoundTag originTag = tag.getCompound("archived_plot_origin");
        if (!originTag.contains("plot_x", Tag.TAG_INT)
                || !originTag.contains("min_section_y", Tag.TAG_INT)
                || !originTag.contains("plot_z", Tag.TAG_INT)) {
            throw new IllegalArgumentException("Incomplete archived_plot_origin");
        }
        var origin = new ArchivedPlotOrigin(
                originTag.getInt("plot_x"),
                originTag.getInt("min_section_y"),
                originTag.getInt("plot_z")
        );

        int maxSectionY = tag.getInt("max_section_y");
        int blockCount = tag.getInt("block_count");
        String displayName = tag.contains("display_name", Tag.TAG_STRING) ? tag.getString("display_name") : null;

        if (!tag.contains("pose", Tag.TAG_COMPOUND) || !tag.contains("local_bounds", Tag.TAG_COMPOUND)) {
            throw new IllegalArgumentException("Missing pose or local_bounds");
        }
        CompoundTag poseTag = tag.getCompound("pose");
        CompoundTag localBoundsTag = tag.getCompound("local_bounds");
        CompoundTag linearVelocityTag = tag.contains("linear_velocity", Tag.TAG_COMPOUND) ? tag.getCompound("linear_velocity") : null;
        CompoundTag angularVelocityTag = tag.contains("angular_velocity", Tag.TAG_COMPOUND) ? tag.getCompound("angular_velocity") : null;
        CompoundTag userDataTag = tag.contains("user_data", Tag.TAG_COMPOUND) ? tag.getCompound("user_data") : null;

        var connected = new ArrayList<UUID>();
        if (tag.contains("explicit_connected_uuids", Tag.TAG_LIST)) {
            ListTag connList = tag.getList("explicit_connected_uuids", Tag.TAG_INT_ARRAY);
            for (Tag entry : connList) {
                connected.add(NbtUtils.loadUUID(entry));
            }
        }

        ListTag chunkList = tag.getList("chunks", Tag.TAG_COMPOUND);
        var chunks = new ArrayList<ArchivedChunk>(chunkList.size());
        for (int i = 0; i < chunkList.size(); i++) {
            chunks.add(chunkFromNbt(chunkList.getCompound(i)));
        }

        List<CompoundTag> plotEntities = fromCompoundListTag(tag, "plot_entities");
        CompoundTag modData = tag.contains("mod_data", Tag.TAG_COMPOUND) ? tag.getCompound("mod_data") : new CompoundTag();

        return new ArchivedSubLevel(
                tag.getUUID("uuid"),
                origin,
                maxSectionY,
                blockCount,
                displayName,
                poseTag,
                localBoundsTag,
                linearVelocityTag,
                angularVelocityTag,
                userDataTag,
                connected,
                chunks,
                plotEntities,
                modData
        );
    }

    private static ArchivedChunk chunkFromNbt(CompoundTag tag) {
        if (!tag.contains("local_chunk_x", Tag.TAG_INT) || !tag.contains("local_chunk_z", Tag.TAG_INT)) {
            throw new IllegalArgumentException("Missing local chunk coordinates");
        }
        int localChunkX = tag.getInt("local_chunk_x");
        int localChunkZ = tag.getInt("local_chunk_z");

        var sections = new TreeMap<Integer, CompoundTag>();
        if (tag.contains("sections", Tag.TAG_COMPOUND)) {
            CompoundTag sectionsTag = tag.getCompound("sections");
            for (String key : sectionsTag.getAllKeys()) {
                int absSectionY = Integer.parseInt(key);
                if (!sectionsTag.contains(key, Tag.TAG_COMPOUND)) {
                    throw new IllegalArgumentException("Section " + key + " is not a CompoundTag");
                }
                sections.put(absSectionY, sectionsTag.getCompound(key));
            }
        }

        List<CompoundTag> blockEntities = fromCompoundListTag(tag, "block_entities");
        List<CompoundTag> blockTicks = fromCompoundListTag(tag, "block_ticks");
        List<CompoundTag> fluidTicks = fromCompoundListTag(tag, "fluid_ticks");

        return new ArchivedChunk(localChunkX, localChunkZ, sections, blockEntities, blockTicks, fluidTicks);
    }

    private static List<CompoundTag> copyTagList(List<CompoundTag> tags) {
        if (tags.isEmpty()) {
            return List.of();
        }
        var copy = new ArrayList<CompoundTag>(tags.size());
        for (CompoundTag tag : tags) {
            copy.add(Objects.requireNonNull(tag, "tag element").copy());
        }
        return Collections.unmodifiableList(copy);
    }

    private static ListTag toCompoundListTag(List<CompoundTag> tags) {
        var list = new ListTag();
        for (CompoundTag tag : tags) {
            list.add(tag.copy());
        }
        return list;
    }

    private static List<CompoundTag> fromCompoundListTag(CompoundTag parent, String key) {
        if (!parent.contains(key, Tag.TAG_LIST)) {
            return List.of();
        }
        ListTag list = parent.getList(key, Tag.TAG_COMPOUND);
        if (list.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<CompoundTag>(list.size());
        for (int i = 0; i < list.size(); i++) {
            result.add(list.getCompound(i));
        }
        return result;
    }
}

package com.moepus.sablebettertps.api.migration;

import com.moepus.sablebettertps.api.migration.spi.StructureConnectivityContributor;
import com.moepus.sablebettertps.api.migration.spi.StructureGroupContributor;
import com.moepus.sablebettertps.api.migration.spi.StructureMigrationContributor;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

/**
 * Public entry point for move-only physical structure migration, vault packing/unpacking,
 * deletion, directory queries, and SPI contributor registration.
 *
 * <p>All mutating operations return a {@link CompletableFuture} and execute asynchronously at the
 * server post-tick commit barrier. Callers must not block the server thread waiting on these
 * futures.
 */
public interface SableStructureApi {

    /**
     * Moves a live physical structure (and optionally its rigid connected component and
     * accompanying world entities) to a target pose within the same or another dimension.
     *
     * <p>Rejected during preflight with {@link MigrationStatus#TELEPORT_FORBIDDEN_BLOCK} if any
     * sub-level in the component contains a block in {@link SableStructureTags#CANNOT_TELEPORT}.
     */
    CompletableFuture<MigrationResult> teleport(TeleportRequest request);

    /**
     * Moves a live physical structure (and optionally its rigid connected component) out of the
     * world into a single-use server vault archive.
     *
     * <p>Rejected during preflight with {@link MigrationStatus#PACK_FORBIDDEN_BLOCK} if any
     * sub-level in the component contains a block in {@link SableStructureTags#CANNOT_PACK}.
     */
    default CompletableFuture<MigrationResult> pack(PackRequest request) {
        return pack(request, members -> new CompoundTag());
    }

    /**
     * Authorize the complete component immediately before capture. Return null to deny, or
     * small, server-only metadata persisted atomically with the archive (e.g. a claim token).
     */
    CompletableFuture<MigrationResult> pack(PackRequest request,
            Function<List<ServerSubLevel>, @Nullable CompoundTag> authorize);

    /**
     * Consumes an unsealed archive. If the packer stored metadata, use the authorizing
     * overload instead so the caller can validate its claim at the commit barrier.
     */
    default CompletableFuture<MigrationResult> unpack(UnpackRequest request) {
        return unpack(request.archiveId(), metadata -> metadata.isEmpty() ? request : null);
    }

    /**
     * Resolve the destination from a copy of trusted metadata. Called again after each
     * hydration wait; return null to cancel if the caller no longer holds the claim.
     */
    CompletableFuture<MigrationResult> unpack(UUID archiveId,
            Function<CompoundTag, @Nullable UnpackRequest> authorize);

    /** Snapshot of active vault IDs for server administration; does not open archives. */
    Set<UUID> archivedIds();

    /** Reads and verifies the archive. For explicit recovery, not listing or tick loops. */
    Optional<CompoundTag> archiveMetadata(UUID archiveId) throws IOException;

    /** Server thread only: true while the current transaction owns this member. */
    boolean isMigrating(UUID subLevelId);

    /**
     * Permanently deletes a live or unloaded sub-level in {@code dimension}.
     */
    CompletableFuture<MigrationResult> delete(ResourceKey<Level> dimension, UUID subLevelId);

    /**
     * Returns {@code true} if the directory has any live or unloaded structures recorded in
     * {@code dimension}.
     */
    boolean hasAnyStoredStructures(ResourceKey<Level> dimension);

    /**
     * Visits directory summaries for all structures recorded in {@code dimension} without
     * allocating intermediate lists.
     */
    void forEachStructure(ResourceKey<Level> dimension, StructureVisitor visitor);

    /**
     * Returns the active API implementation, throwing if no engine is currently registered.
     */
    static SableStructureApi get() {
        SableStructureApi api = Holder.INSTANCE.get();
        if (api == null) {
            throw new IllegalStateException("SableStructureApi implementation is not registered");
        }
        return api;
    }

    /**
     * Returns the active API implementation, or {@code null} if none is registered.
     */
    static @Nullable SableStructureApi getOrNull() {
        return Holder.INSTANCE.get();
    }

    /**
     * Registers a {@link StructureConnectivityContributor} globally. May be called during mod
     * initialization before a server instance starts.
     */
    static void registerConnectivityContributor(StructureConnectivityContributor contributor) {
        Objects.requireNonNull(contributor, "contributor");
        Objects.requireNonNull(contributor.modId(), "contributor.modId()");
        if (!Holder.CONNECTIVITY.contains(contributor)) {
            Holder.CONNECTIVITY.add(contributor);
        }
    }

    /**
     * Registers a {@link StructureMigrationContributor} globally. May be called during mod
     * initialization before a server instance starts.
     */
    static void registerMigrationContributor(StructureMigrationContributor contributor) {
        Objects.requireNonNull(contributor, "contributor");
        Objects.requireNonNull(contributor.modId(), "contributor.modId()");
        if (!Holder.MIGRATION.contains(contributor)) {
            Holder.MIGRATION.add(contributor);
        }
    }

    /** Register once during mod initialization. Each payload has a unique owner. */
    static void registerGroupContributor(StructureGroupContributor contributor) {
        String id = Objects.requireNonNull(contributor.modId());
        synchronized (Holder.GROUPS) {
            if (Holder.GROUPS.stream().anyMatch(existing -> id.equals(existing.modId()))) {
                throw new IllegalArgumentException("Duplicate group contributor: " + id);
            }
            Holder.GROUPS.add(contributor);
        }
    }

    @ApiStatus.Internal
    static List<StructureGroupContributor> groupContributors() {
        return Collections.unmodifiableList(Holder.GROUPS);
    }

    /**
     * Registers the global API delegate.
     */
    @ApiStatus.Internal
    static void register(SableStructureApi implementation) {
        Holder.INSTANCE.set(Objects.requireNonNull(implementation, "implementation"));
    }

    /**
     * Clears the global API delegate if it matches {@code expected}.
     */
    @ApiStatus.Internal
    static void unregister(SableStructureApi expected) {
        Objects.requireNonNull(expected, "expected");
        Holder.INSTANCE.compareAndSet(expected, null);
    }

    /**
     * Returns an unmodifiable live view of registered connectivity contributors without copying.
     */
    @ApiStatus.Internal
    static List<StructureConnectivityContributor> connectivityContributors() {
        return Holder.CONNECTIVITY_VIEW;
    }

    /**
     * Returns an unmodifiable live view of registered migration contributors without copying.
     */
    @ApiStatus.Internal
    static List<StructureMigrationContributor> migrationContributors() {
        return Holder.MIGRATION_VIEW;
    }

    final class Holder {
        private static final CopyOnWriteArrayList<StructureGroupContributor> GROUPS = new CopyOnWriteArrayList<>();
        private static final AtomicReference<SableStructureApi> INSTANCE = new AtomicReference<>();
        private static final CopyOnWriteArrayList<StructureConnectivityContributor> CONNECTIVITY =
                new CopyOnWriteArrayList<>();
        private static final CopyOnWriteArrayList<StructureMigrationContributor> MIGRATION =
                new CopyOnWriteArrayList<>();
        private static final List<StructureConnectivityContributor> CONNECTIVITY_VIEW =
                Collections.unmodifiableList(CONNECTIVITY);
        private static final List<StructureMigrationContributor> MIGRATION_VIEW =
                Collections.unmodifiableList(MIGRATION);

        private Holder() {}
    }
}

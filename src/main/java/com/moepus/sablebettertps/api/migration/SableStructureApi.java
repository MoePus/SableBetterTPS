package com.moepus.sablebettertps.api.migration;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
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

    CompletableFuture<MigrationResult> teleport(TeleportRequest request);

    CompletableFuture<MigrationResult> pack(PackRequest request);

    CompletableFuture<MigrationResult> unpack(UnpackRequest request);

    CompletableFuture<MigrationResult> delete(ResourceKey<Level> dimension, UUID subLevelId);

    boolean hasAnyStoredStructures(ResourceKey<Level> dimension);

    void forEachStructure(ResourceKey<Level> dimension, StructureVisitor visitor);

    default void registerConnectivityContributor(StructureConnectivityContributor contributor) {
        addConnectivityContributor(contributor);
    }

    default void registerMigrationContributor(StructureMigrationContributor contributor) {
        addMigrationContributor(contributor);
    }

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
     * Registers the global API delegate.
     */
    static void register(SableStructureApi implementation) {
        Holder.INSTANCE.set(Objects.requireNonNull(implementation, "implementation"));
    }

    /**
     * Clears the global API delegate if it matches {@code expected}.
     */
    static void unregister(SableStructureApi expected) {
        Objects.requireNonNull(expected, "expected");
        Holder.INSTANCE.compareAndSet(expected, null);
    }

    /**
     * Registers a {@link StructureConnectivityContributor} globally. May be called during mod
     * initialization before a server instance starts.
     */
    static void addConnectivityContributor(StructureConnectivityContributor contributor) {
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
    static void addMigrationContributor(StructureMigrationContributor contributor) {
        Objects.requireNonNull(contributor, "contributor");
        Objects.requireNonNull(contributor.modId(), "contributor.modId()");
        if (!Holder.MIGRATION.contains(contributor)) {
            Holder.MIGRATION.add(contributor);
        }
    }

    /**
     * Returns an unmodifiable live view of registered connectivity contributors without copying.
     */
    static List<StructureConnectivityContributor> connectivityContributors() {
        return Holder.CONNECTIVITY_VIEW;
    }

    /**
     * Returns an unmodifiable live view of registered migration contributors without copying.
     */
    static List<StructureMigrationContributor> migrationContributors() {
        return Holder.MIGRATION_VIEW;
    }

    final class Holder {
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

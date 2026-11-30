// Formal-Spec: formal/SableBetterTpsVerify/ChunkStatusAndTracking.lean sha256:91a3a9aaada3faf449fbf47d048cd4120afdb7fd4f429688933057941614fc0b
package com.moepus.sablebettertps.tracking;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

public final class PlayerTrackingPurger {
    private PlayerTrackingPurger() {}

    public static void purgeAcrossServer(MinecraftServer server, UUID playerUuid) {
        for (var level : server.getAllLevels()) {
            purgeInLevel(level, playerUuid);
        }
    }

    public static void purgeOtherLevels(MinecraftServer server, ServerLevel currentLevel, UUID playerUuid) {
        for (var level : server.getAllLevels()) {
            if (level != currentLevel) purgeInLevel(level, playerUuid);
        }
    }

    public static void purgeInLevel(ServerLevel level, UUID playerUuid) {
        var container = SubLevelContainer.getContainer(level);
        if (container != null) {
            ((TrackingPurgeAccess) container.trackingSystem()).sablebettertps$purgePlayer(container, playerUuid);
        }
    }

    public static ServerPlayer playerInLevel(ServerPlayer player, ServerLevel level) {
        return player != null && player.serverLevel() == level ? player : null;
    }

    public static void purgePlayer(UUID uuid, Set<UUID> updating, Iterable<? extends SubLevel> loaded, Iterable<SubLevel> queued) {
        updating.remove(uuid);
        for (var sub : loaded) ((ServerSubLevel) sub).getTrackingPlayers().remove(uuid);
        for (var sub : queued) ((ServerSubLevel) sub).getTrackingPlayers().remove(uuid);
    }
}

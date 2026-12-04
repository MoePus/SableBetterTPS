// Formal-Spec: formal/SableBetterTpsVerify/TrackingSinglePass.lean sha256:771ce8cee9a9b20fe5a2eb8419206c37ab9703edb2689a2e9d0df1c9fdbb96a7
package com.moepus.sablebettertps.tracking;

import com.moepus.sablebettertps.SableBetterTps;
import com.moepus.sablebettertps.config.ConfigManager;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

@EventBusSubscriber(modid = SableBetterTps.MODID)
public final class TrackingSyncEventHandler {
    private TrackingSyncEventHandler() {}

    @SubscribeEvent
    public static void changedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (ConfigManager.get().trackingSync() && event.getEntity() instanceof ServerPlayer player) {
            var oldLevel = player.serverLevel().getServer().getLevel(event.getFrom());
            if (oldLevel != null && oldLevel != player.serverLevel()) {
                PlayerTrackingPurger.purgeInLevel(oldLevel, player.getUUID());
            }
        }
    }

    @SubscribeEvent
    public static void respawned(PlayerEvent.PlayerRespawnEvent event) {
        if (ConfigManager.get().trackingSync() && event.getEntity() instanceof ServerPlayer player) {
            var current = player.serverLevel();
            PlayerTrackingPurger.purgeOtherLevels(current.getServer(), current, player.getUUID());
        }
    }

    @SubscribeEvent
    public static void loggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (ConfigManager.get().trackingSync() && event.getEntity() instanceof ServerPlayer player) {
            PlayerTrackingPurger.purgeAcrossServer(player.serverLevel().getServer(), player.getUUID());
        }
    }
}

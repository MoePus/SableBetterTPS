// Formal-Spec: formal/SableBetterTpsVerify/TrackingSinglePass.lean sha256:771ce8cee9a9b20fe5a2eb8419206c37ab9703edb2689a2e9d0df1c9fdbb96a7
package com.moepus.sablebettertps.mixin.tracking;

import com.moepus.sablebettertps.tracking.PlayerTrackingPurger;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.mixinlite.injector.InjectLite;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerTrackingMixin {
    @InjectLite(method = "changeDimension(Lnet/minecraft/world/level/portal/DimensionTransition;)Lnet/minecraft/world/entity/Entity;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;removePlayerImmediately(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/entity/Entity$RemovalReason;)V"))
    private void sablebettertps$purgeDepartingPlayer() {
        var player = (ServerPlayer) (Object) this;
        PlayerTrackingPurger.purgeInLevel(player.serverLevel(), player.getUUID());
    }
}

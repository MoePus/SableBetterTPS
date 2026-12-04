// Formal-Spec: formal/SableBetterTpsVerify/TrackingSinglePass.lean sha256:771ce8cee9a9b20fe5a2eb8419206c37ab9703edb2689a2e9d0df1c9fdbb96a7
package com.moepus.sablebettertps.mixin.tracking;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.moepus.sablebettertps.tracking.*;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelTrackingPlugin;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.system.SubLevelTrackingSystem;
import foundry.veil.api.network.VeilPacketManager;
import java.util.*;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = SubLevelTrackingSystem.class, priority = 900, remap = false)
abstract class SubLevelTrackingSystemMixin implements TrackingPurgeAccess, SubLevelTrackingEngine.Access {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private List<SubLevel> additionQueue;
    @Shadow @Final private Set<UUID> currentlyUpdatingPlayers;
    @Shadow @Final private Set<UUID> pluginNeededPlayers;
    @Shadow @Final private List<SubLevelTrackingPlugin> plugins;
    @Shadow private int interpolationTick;
    @Shadow private long lastSendMs;
    @Shadow protected abstract boolean shouldLoad(Player player, Vector3dc position);
    @Shadow protected abstract void sendFullSync(ServerPlayer player, ServerSubLevel ship, CustomPacketPayload extra);
    @Shadow protected abstract void sendRemoval(VeilPacketManager.PacketSink sink, ServerSubLevel ship);
    @Shadow private static long getSubLevelLong(ServerSubLevel ship, SubLevelContainer container) { throw new AssertionError(); }

    @Unique private final SubLevelTrackingEngine sablebettertps$engine = new SubLevelTrackingEngine();

    @ModifyExpressionValue(method = "lambda$serverWidePlayerSink$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/PlayerList;getPlayer(Ljava/util/UUID;)Lnet/minecraft/server/level/ServerPlayer;"))
    private ServerPlayer sablebettertps$localPlayer(ServerPlayer candidate) {
        return PlayerTrackingPurger.playerInLevel(candidate, level);
    }

    /** @author MoePus
     * @reason Collect membership, bounds and pre-plugin interpolation changes in container order with isolated tick frames. */
    @Overwrite
    public void tick(SubLevelContainer container) {
        var frame = sablebettertps$engine.beginTick(this, container);
        try {
            var removals = frame.removals();
            for (int i = 0; i < removals.size(); i += 2) {
                sendRemoval(VeilPacketManager.player((ServerPlayer) removals.get(i)), (ServerSubLevel) removals.get(i + 1));
            }
            sablebettertps$engine.finishTick(this, container, frame);
        } finally {
            sablebettertps$engine.endTick(frame);
        }
    }

    @Override
    public void sablebettertps$purgePlayer(SubLevelContainer container, UUID playerUuid) {
        sablebettertps$engine.purgePlayer(this, container, playerUuid);
    }

    @Override public ServerLevel sablebettertps$level() { return level; }
    @Override public List<SubLevel> sablebettertps$additionQueue() { return additionQueue; }
    @Override public Set<UUID> sablebettertps$currentlyUpdatingPlayers() { return currentlyUpdatingPlayers; }
    @Override public Set<UUID> sablebettertps$pluginNeededPlayers() { return pluginNeededPlayers; }
    @Override public List<SubLevelTrackingPlugin> sablebettertps$plugins() { return plugins; }
    @Override public int sablebettertps$interpolationTick() { return interpolationTick; }
    @Override public int sablebettertps$nextInterpolationTick() { return interpolationTick++; }
    @Override public long sablebettertps$lastSendMs() { return lastSendMs; }
    @Override public void sablebettertps$setLastSendMs(long value) { lastSendMs = value; }
    @Override public boolean sablebettertps$shouldLoad(Player player, Vector3dc position) { return shouldLoad(player, position); }
    @Override public void sablebettertps$sendFullSync(ServerPlayer player, ServerSubLevel ship, CustomPacketPayload extra) { sendFullSync(player, ship, extra); }
    @Override public void sablebettertps$sendRemoval(VeilPacketManager.PacketSink sink, ServerSubLevel ship) { sendRemoval(sink, ship); }
    @Override public long sablebettertps$subLevelLong(ServerSubLevel ship, SubLevelContainer container) { return getSubLevelLong(ship, container); }
}

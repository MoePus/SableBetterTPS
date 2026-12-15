package com.moepus.sablebettertps.mixin.migration;

import com.moepus.sablebettertps.migration.engine.ClientDimensionGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftDimensionChangeMixin {
    @Shadow @Nullable public ClientLevel level;

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void sablebettertps$onSetLevel(ClientLevel nextLevel, ReceivingLevelScreen.Reason reason, CallbackInfo ci) {
        ClientDimensionGuard.onClientLevelChange(this.level, nextLevel);
    }
}

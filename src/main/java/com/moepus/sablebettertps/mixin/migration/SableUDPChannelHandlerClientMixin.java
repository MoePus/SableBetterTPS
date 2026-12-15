package com.moepus.sablebettertps.mixin.migration;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.moepus.sablebettertps.migration.engine.ClientDimensionGuard;
import dev.ryanhcode.sable.network.client.SableClientNetworkEventLoop;
import dev.ryanhcode.sable.network.udp.AddressedSableUDPPacket;
import dev.ryanhcode.sable.network.udp.handler.SableUDPChannelHandlerClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = SableUDPChannelHandlerClient.class, remap = false)
abstract class SableUDPChannelHandlerClientMixin {
    @WrapOperation(
            method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Ldev/ryanhcode/sable/network/udp/AddressedSableUDPPacket;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ldev/ryanhcode/sable/network/client/SableClientNetworkEventLoop;tell(Ljava/lang/Runnable;)V"
            )
    )
    private void sablebettertps$guardUdpDimensionEpoch(
            SableClientNetworkEventLoop eventLoop,
            Runnable runnable,
            Operation<Void> original,
            @Local(argsOnly = true) AddressedSableUDPPacket packet
    ) {
        final long capturedEpoch = ClientDimensionGuard.currentEpoch();
        if (packet != null && ClientDimensionGuard.shouldDropUdpPacket(packet.packet())) {
            return;
        }
        original.call(eventLoop, (Runnable) () -> {
            if (capturedEpoch != ClientDimensionGuard.currentEpoch()
                    || (packet != null && ClientDimensionGuard.shouldDropUdpPacket(packet.packet()))) {
                return;
            }
            runnable.run();
        });
    }
}

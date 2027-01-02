package com.moepus.sablebettertps.mixin.migration;

import com.moepus.sablebettertps.migration.engine.RapierConstraintRegistry.RopeEndpoints;
import dev.ryanhcode.sable.api.physics.object.rope.RopeHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopePhysicsObject;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RopePhysicsObject.class, remap = false)
abstract class RopePhysicsObjectMixin implements RopeEndpoints {
    @Shadow protected RopeHandle handle;
    @Unique private UUID sablebettertps$start;
    @Unique private UUID sablebettertps$end;

    // Sable only caches START for segment edits. Track both ends actually applied to this handle.
    @Inject(method = "setAttachment", at = @At("RETURN"))
    private void sablebettertps$attached(RopeHandle.AttachmentPoint point, Vector3dc location,
                                         @Nullable ServerSubLevel sub, CallbackInfo ci) {
        if (handle == null) return;
        UUID id = sub == null ? null : sub.getUniqueId();
        if (point == RopeHandle.AttachmentPoint.START) sablebettertps$start = id;
        else sablebettertps$end = id;
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void sablebettertps$forgetAttachments(CallbackInfo ci) {
        sablebettertps$start = null;
        sablebettertps$end = null;
    }

    @Override public RopeHandle sablebettertps$ropeHandle() { return handle; }
    @Override public UUID sablebettertps$startId() { return sablebettertps$start; }
    @Override public UUID sablebettertps$endId() { return sablebettertps$end; }
}

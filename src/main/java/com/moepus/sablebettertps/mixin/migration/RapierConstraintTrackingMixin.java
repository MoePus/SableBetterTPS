package com.moepus.sablebettertps.mixin.migration;

import com.moepus.sablebettertps.migration.engine.RapierConstraintRegistry;
import dev.ryanhcode.sable.api.physics.PhysicsPipelineBody;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopeHandle;
import dev.ryanhcode.sable.api.physics.object.rope.RopePhysicsObject;
import dev.ryanhcode.sable.physics.impl.rapier.RapierPhysicsPipeline;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = RapierPhysicsPipeline.class, remap = false)
abstract class RapierConstraintTrackingMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method = "addConstraint", at = @At("RETURN"))
    private <T extends PhysicsConstraintHandle> void sablebettertps$trackConstraint(
            PhysicsPipelineBody body1,
            PhysicsPipelineBody body2,
            PhysicsConstraintConfiguration<T> config,
            CallbackInfoReturnable<T> cir
    ) {
        RapierConstraintRegistry.recordConstraint(this.level, body1, body2, config, cir.getReturnValue());
    }

    @Inject(method = "addRope", at = @At("RETURN"))
    private void sablebettertps$trackRope(
            RopePhysicsObject rope,
            CallbackInfoReturnable<RopeHandle> cir
    ) {
        RapierConstraintRegistry.recordRope(this.level, rope, cir.getReturnValue());
    }

    @Inject(method = "remove(Ldev/ryanhcode/sable/sublevel/ServerSubLevel;)V", at = @At("HEAD"))
    private void sablebettertps$untrackSubLevel(ServerSubLevel subLevel, CallbackInfo ci) {
        RapierConstraintRegistry.onSubLevelRemoved(this.level, subLevel);
    }

    @Inject(method = "dispose", at = @At("HEAD"))
    private void sablebettertps$clearLevelConstraints(CallbackInfo ci) {
        RapierConstraintRegistry.onLevelDisposed(this.level);
    }
}

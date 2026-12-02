// Formal-Spec: formal/SableBetterTpsVerify/SourcePin.lean sha256:0fa8da50882334ba5fb26e0cbcf511bb01239691e3970e6f4a208ebaa4323b94
package com.moepus.sablebettertps;

import com.moepus.sablebettertps.config.SableBetterTpsConfig;
import java.util.function.Predicate;

public enum MixinFeature {
    NATIVE_RAPIER("rapier", SableBetterTpsConfig::nativeRapier),
    STORAGE_ENGINE("storage", SableBetterTpsConfig::storageEngine),
    LIFECYCLE_GUARD("lifecycle", SableBetterTpsConfig::lifecycleGuard),
    TRACKING_SYNC("tracking", SableBetterTpsConfig::trackingSync),
    ENTITY_COLLISION("collision", SableBetterTpsConfig::entityCollision);

    final String mixinPrefix;
    private final Predicate<SableBetterTpsConfig> enabled;

    MixinFeature(String subpackage, Predicate<SableBetterTpsConfig> enabled) {
        this.mixinPrefix = MixinPlugin.MIXIN_PACKAGE + subpackage + ".";
        this.enabled = enabled;
    }

    public boolean isEnabled(SableBetterTpsConfig config) {
        return enabled.test(config);
    }
}

// Formal-Spec: formal/SableBetterTpsVerify/SourcePin.lean sha256:0fa8da50882334ba5fb26e0cbcf511bb01239691e3970e6f4a208ebaa4323b94
package com.moepus.sablebettertps;

import com.moepus.sablebettertps.config.ConfigManager;
import com.moepus.sablebettertps.config.SableBetterTpsConfig;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.ZipInputStream;
import net.jpountz.lz4.LZ4FrameInputStream;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class MixinPlugin implements IMixinConfigPlugin {
    static final String MIXIN_PACKAGE = "com.moepus.sablebettertps.mixin.";

    @Override
    public void onLoad(String mixinPackage) {
        if (ConfigManager.get().nativeRapier() && !isBundledNativeSupportedOnHost()) {
            com.mojang.logging.LogUtils.getLogger().info("Using Sable's platform native on {} {}",
                    System.getProperty("os.name"), System.getProperty("os.arch"));
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return shouldApply(targetClassName, mixinClassName, ConfigManager.get(), MixinPlugin::classPresent);
    }

    static boolean shouldApply(String targetClassName, String mixinClassName, SableBetterTpsConfig config,
                               Predicate<String> classPresent) {
        if (mixinClassName.startsWith(MIXIN_PACKAGE + "compat.create.")) {
            return MixinFeature.LIFECYCLE_GUARD.isEnabled(config) && classPresent.test(targetClassName);
        }
        if (mixinClassName.startsWith(MIXIN_PACKAGE + "ticket.")) {
            return MixinFeature.LIFECYCLE_GUARD.isEnabled(config);
        }
        if (mixinClassName.startsWith(MIXIN_PACKAGE + "migration.")) {
            if (mixinClassName.contains("Client") || mixinClassName.contains("Minecraft")) {
                return classPresent.test("net.minecraft.client.Minecraft") && classPresent.test(targetClassName);
            }
            return classPresent.test(targetClassName);
        }
        for (var feature : MixinFeature.values()) {
            if (mixinClassName.startsWith(feature.mixinPrefix)) {
                return feature.isEnabled(config) && (feature != MixinFeature.NATIVE_RAPIER || isBundledNativeSupportedOnHost());
            }
        }
        return true;
    }

    static boolean isBundledNativeSupportedOnHost() {
        return isBundledNativeSupportedOnHost(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static boolean isBundledNativeSupportedOnHost(String os, String arch) {
        return NativeArchive.entries.contains(nativeEntry(os, arch));
    }

    public static String nativeEntry(String os, String arch) {
        String cpu = switch (arch.toLowerCase(Locale.ROOT)) {
            case "x86_64", "amd64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> "";
        };
        String suffix = os.startsWith("Windows") ? "windows.dll" : os.startsWith("Linux") ? "linux.so"
                : os.startsWith("Mac") ? "macos.dylib" : "";
        return cpu.isEmpty() || suffix.isEmpty() ? "" : "sable_rapier_" + cpu + "_" + suffix;
    }

    private static final class NativeArchive {
        static final Set<String> entries = read();

        private static Set<String> read() {
            try (var resource = SableBetterTps.class.getResourceAsStream("/natives/sable_rapier/sable_rapier_binaries.zip.l4z")) {
                if (resource == null) return Set.of();
                try (var zip = new ZipInputStream(new LZ4FrameInputStream(resource))) {
                    var names = new HashSet<String>();
                    for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) names.add(entry.getName());
                    return names;
                }
            } catch (IOException ex) {
                com.mojang.logging.LogUtils.getLogger().error("Cannot read bundled native archive", ex);
                return Set.of();
            }
        }
    }

    private static boolean classPresent(String name) {
        return MixinPlugin.class.getClassLoader().getResource(name.replace('.', '/') + ".class") != null;
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public List<String> getMixins() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName.equals(MIXIN_PACKAGE + "rapier.Rapier3DMixin")) {
            for (var method : targetClass.methods) {
                if (switch (method.name + method.desc) {
                    case "tryReadBodyMotion(JI[D)Z", "removeOwnedChunk(JIIII)V", "readBodyStatesBatch(J[II[D)I",
                         "createVoxelMaterial(DDDZLjava/lang/Object;[D)I" -> true;
                    default -> false;
                }) method.access = (method.access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
            }
        }
    }
}

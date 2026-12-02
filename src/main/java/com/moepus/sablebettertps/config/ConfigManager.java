package com.moepus.sablebettertps.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.file.FileNotFoundAction;
import com.electronwill.nightconfig.core.io.WritingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import net.neoforged.fml.loading.FMLPaths;

public final class ConfigManager {
    private static volatile SableBetterTpsConfig active;

    private ConfigManager() {}

    public static SableBetterTpsConfig get() {
        var config = active;
        return config != null ? config : initialize();
    }

    private static synchronized SableBetterTpsConfig initialize() {
        if (active == null) {
            active = loadOrDefault(FMLPaths.CONFIGDIR.get().resolve("sablebettertps.toml"));
        }
        return active;
    }

    public static SableBetterTpsConfig loadOrDefault(Path path) {
        try {
            return loadFrom(path);
        } catch (RuntimeException ex) {
            com.mojang.logging.LogUtils.getLogger().error("Invalid configuration in {}, falling back to defaults", path, ex);
            return SableBetterTpsConfig.defaults();
        }
    }

    public static SableBetterTpsConfig loadFrom(Path path) {
        var format = TomlFormat.instance();
        var toml = Files.notExists(path) ? TomlFormat.newConfig(LinkedHashMap::new)
                : format.createParser().parse(path, FileNotFoundAction.THROW_ERROR);
        int previousSize = toml.size();
        var defaults = SableBetterTpsConfig.defaults();
        addDefault(toml, "nativeRapier", defaults.nativeRapier(), "Use the bundled Rapier physics library.");
        addDefault(toml, "storageEngine", defaults.storageEngine(), "Save sublevels and their holding chunks transactionally.");
        addDefault(toml, "lifecycleGuard", defaults.lifecycleGuard(), "Clean up incomplete sublevel loads and removals.");
        addDefault(toml, "trackingSync", defaults.trackingSync(), "Synchronize sublevel tracking across dimension changes.");
        addDefault(toml, "entityCollision", defaults.entityCollision(), "Prune sublevel entity collision trajectories and scan sparse non-air voxels.");
        addDefault(toml, "dependencyTicketCap", defaults.dependencyTicketCap(), "Maximum number of dependency chunk tickets.");

        var config = new SableBetterTpsConfig(toml.get("nativeRapier"), toml.get("storageEngine"),
                toml.get("lifecycleGuard"), toml.get("trackingSync"), toml.get("entityCollision"),
                Math.clamp(toml.getLong("dependencyTicketCap"), Integer.MIN_VALUE, Integer.MAX_VALUE));
        if (toml.size() != previousSize) {
            try {
                Files.createDirectories(path.toAbsolutePath().getParent());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            format.createWriter().write(toml, path, WritingMode.REPLACE_ATOMIC);
        }
        return config;
    }

    private static void addDefault(CommentedConfig toml, String key, Object value, String comment) {
        if (toml.add(key, value)) {
            toml.setComment(key, " " + comment);
        } else {
            Object input = toml.get(key);
            if (value instanceof Boolean ? !(input instanceof Boolean) : !(input instanceof Integer || input instanceof Long))
                throw new IllegalArgumentException("Expected " + (value instanceof Boolean ? "boolean" : "integer") + " for " + key);
        }
    }
}

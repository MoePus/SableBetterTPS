package com.moepus.sablebettertps;

import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.moepus.sablebettertps.config.ConfigManager;
import com.moepus.sablebettertps.config.SableBetterTpsConfig;
import com.simibubi.create.content.schematics.packet.SchematicPlacePacket;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class ScaffoldSmokeTest {
    private static final String MIXINS = "com.moepus.sablebettertps.mixin.";
    private static final String CREATE_TARGET = SchematicPlacePacket.class.getName();

    @TempDir
    Path tempDir;

    @Test
    void writesCommentedDefaultsOnFirstLoad() throws IOException {
        var path = tempDir.resolve("config/sablebettertps.toml");
        var expected = new SableBetterTpsConfig(true, true, true, true, true, 256);
        assertEquals(expected, ConfigManager.loadFrom(path));
        String written = Files.readString(path);
        assertTrue(written.lines().anyMatch(line -> line.startsWith("#")));
        assertTrue(written.contains("dependencyTicketCap = 256"));
        assertEquals(expected, ConfigManager.loadFrom(path));
        assertEquals(written, Files.readString(path));
    }

    @Test
    void fillsMissingKeysAndClampsNegativeTicketCaps() throws IOException {
        var path = tempDir.resolve("sablebettertps.toml");
        Files.writeString(path, "# Keep this comment\nnativeRapier = false\ndependencyTicketCap = 128\n");
        assertEquals(new SableBetterTpsConfig(false, true, true, true, true, 128), ConfigManager.loadFrom(path));
        String completed = Files.readString(path);
        assertTrue(completed.contains("# Keep this comment"));
        assertTrue(completed.contains("storageEngine = true"));

        Files.writeString(path, "dependencyTicketCap = -12\n");
        assertEquals(0, ConfigManager.loadFrom(path).dependencyTicketCap());
    }

    @Test void invalidTomlValuesIdentifyTheirKey() throws IOException {
        var path = tempDir.resolve("sablebettertps.toml");
        for (var entry : List.of("storageEngine = \"false\"", "dependencyTicketCap = 1.25")) {
            Files.writeString(path, entry);
            var failure = assertThrows(IllegalArgumentException.class, () -> ConfigManager.loadFrom(path));
            assertTrue(failure.getMessage().contains(entry.split(" ")[0]));
            assertEquals(SableBetterTpsConfig.defaults(), ConfigManager.loadOrDefault(path));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "nativeRapier, rapier, true",
            "storageEngine, storage, true",
            "lifecycleGuard, lifecycle, true",
            "lifecycleGuard, ticket, true",
            "trackingSync, tracking, true",
            "entityCollision, collision, true"
    })
    void gatesEachMixinPackageByItsOwnSetting(String key, String pkg, boolean defaultEnabled) throws IOException {
        String mixin = MIXINS + pkg + ".ExampleMixin";
        var path = tempDir.resolve("sablebettertps.toml");
        boolean expectedDefault = defaultEnabled && (!pkg.equals("rapier") || MixinPlugin.isBundledNativeSupportedOnHost());
        assertEquals(expectedDefault,
                MixinPlugin.shouldApply("target", mixin, SableBetterTpsConfig.defaults(), name -> false));
        Files.writeString(path, key + " = true\n");
        assertEquals(!pkg.equals("rapier") || MixinPlugin.isBundledNativeSupportedOnHost(),
                MixinPlugin.shouldApply("target", mixin, ConfigManager.loadFrom(path), name -> false));
        Files.writeString(path, key + " = false\n");
        assertFalse(MixinPlugin.shouldApply("target", mixin, ConfigManager.loadFrom(path), name -> true));
    }

    @Test
    void createMixinsRequireLifecycleGuardAndTargetBytecode() throws IOException {
        try (var stream = getClass().getResourceAsStream("/sablebettertps.mixins.json")) {
            assertNotNull(stream);
            var config = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(MixinPlugin.class.getName(), config.get("plugin").getAsString());
            assertTrue(config.getAsJsonArray("mixins").contains(new JsonPrimitive("lifecycle.SubLevelContainerAllocationMixin")));
        }
        String mixin = MIXINS + "compat.create.SchematicPlacePacketMixin";
        var enabled = SableBetterTpsConfig.defaults();
        assertFalse(MixinPlugin.shouldApply(CREATE_TARGET, mixin, enabled, name -> false));
        assertTrue(MixinPlugin.shouldApply(CREATE_TARGET, mixin, enabled, CREATE_TARGET::equals));
        var disabled = new SableBetterTpsConfig(true, true, false, true, true, 256);
        assertFalse(MixinPlugin.shouldApply(CREATE_TARGET, mixin, disabled, name -> fail("Unexpected target lookup")));
    }

    @Test
    void declaresConflictingModsAcrossPublishedVersions() throws Exception {
        try (var stream = getClass().getResourceAsStream("/META-INF/neoforge.mods.toml")) {
            var config = new com.electronwill.nightconfig.toml.TomlParser().parse(stream);
            List<com.electronwill.nightconfig.core.Config> deps = config.get("dependencies.sablebettertps");
            var sable = deps.stream().filter(d -> "sable".equals(d.get("modId"))).findFirst().orElseThrow();
            assertEquals("[2.0.6,2.0.8)", sable.get("versionRange"));
            var sableRange = org.apache.maven.artifact.versioning.VersionRange.createFromVersionSpec(sable.get("versionRange"));
            assertTrue(sableRange.containsVersion(new org.apache.maven.artifact.versioning.DefaultArtifactVersion("2.0.6")));
            assertTrue(sableRange.containsVersion(new org.apache.maven.artifact.versioning.DefaultArtifactVersion("2.0.7")));
            assertFalse(sableRange.containsVersion(new org.apache.maven.artifact.versioning.DefaultArtifactVersion("2.0.5")));
            assertFalse(sableRange.containsVersion(new org.apache.maven.artifact.versioning.DefaultArtifactVersion("2.0.8")));
            for (String id : List.of("sablecat", "fucksable")) {
                var dep = deps.stream().filter(d -> id.equals(d.get("modId"))).findFirst().orElseThrow();
                assertEquals("incompatible", dep.get("type"));
                assertEquals("BOTH", dep.get("side"));
                assertEquals("NONE", dep.get("ordering"));
                String range = dep.get("versionRange");
                assertEquals("[0,)", range);
                var versions = org.apache.maven.artifact.versioning.VersionRange.createFromVersionSpec(range);
                for (String v : List.of("0.0.0", "0.0.1-alpha", "0.1.0", "1.0.0", "2.0.0")) {
                    assertTrue(versions.containsVersion(new org.apache.maven.artifact.versioning.DefaultArtifactVersion(v)));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"Windows 11,amd64,sable_rapier_x86_64_windows.dll", "Windows 10,x86_64,sable_rapier_x86_64_windows.dll",
            "Windows 11,aarch64,sable_rapier_aarch64_windows.dll", "Linux,amd64,sable_rapier_x86_64_linux.so",
            "Linux,aarch64,sable_rapier_aarch64_linux.so", "Mac OS X,amd64,sable_rapier_x86_64_macos.dylib",
            "Linux,arm64,sable_rapier_aarch64_linux.so", "Mac OS X,aarch64,sable_rapier_aarch64_macos.dylib",
            "Linux,riscv64,''", "FreeBSD,amd64,''"})
    void selectsNativeByHost(String os, String arch, String expected) {
        assertEquals(expected, MixinPlugin.nativeEntry(os, arch));
        assertEquals(!expected.isEmpty(), MixinPlugin.isBundledNativeSupportedOnHost(os, arch));
    }
}

package me.nolag;

import me.nolag.config.ConfigIOStore;
import me.nolag.config.ConfigMigrationService;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoLagConfigReloadTest {

    @Test
    void applyParsedConfigurationPreservesYamlCommentsAndDropsRemovedKeys() {
        YamlConfiguration live = new YamlConfiguration();
        live.set("stale.removed-key", true);
        live.set("settings.example", "old");

        String rawYaml = """
                # Primary settings header
                settings:
                  # Inline section comment
                  example: "new"
                """;
        YamlConfiguration snapshot = new YamlConfiguration();
        try {
            snapshot.loadFromString(rawYaml);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        NoLag.applyParsedConfiguration(live, rawYaml, snapshot);

        assertFalse(live.contains("stale.removed-key"));
        assertEquals("new", live.getString("settings.example"));
        String serialized = live.saveToString();
        assertTrue(serialized.contains("# Primary settings header"));
        assertTrue(serialized.contains("# Inline section comment"));
    }

    @Test
    void writeConfigAtomicallyOverwritesContentWithoutLeavingTempFiles() throws Exception {
        Path tempDir = Files.createTempDirectory("nolag-config-test-");
        try {
            Path configPath = tempDir.resolve("config.yml");
            NoLag.writeConfigAtomically(configPath, "version: 1\n");
            NoLag.writeConfigAtomically(configPath, "version: 2\n");

            assertEquals("version: 2\n", Files.readString(configPath));
            try (var stream = Files.list(tempDir)) {
                List<Path> entries = stream.toList();
                assertEquals(List.of(configPath), entries);
            }
        } finally {
            try (var stream = Files.walk(tempDir)) {
                for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    @Test
    void applyParsedConfigurationPreservesExistingKeysWhenYamlIsInvalid() {
        YamlConfiguration live = new YamlConfiguration();
        live.set("settings.tps-threshold", 17.5);
        live.set("features.netty-protection.enabled", true);

        YamlConfiguration emptySnapshot = new YamlConfiguration();
        boolean applied = NoLag.applyParsedConfiguration(live, "settings:\n  tps-threshold: [unclosed", emptySnapshot);

        assertFalse(applied);
        assertEquals(17.5, live.getDouble("settings.tps-threshold"));
        assertTrue(live.getBoolean("features.netty-protection.enabled"));
    }

    @Test
    void migrateAntiCheatSettingsSkipsEmptyAndSimplifiedConfigsWithoutAddingVersion() {
        YamlConfiguration emptyConfig = new YamlConfiguration();
        assertFalse(NoLag.migrateAntiCheatSettings(emptyConfig));
        assertFalse(emptyConfig.contains("anticheat.config-version", true));

        YamlConfiguration simplifiedConfig = new YamlConfiguration();
        simplifiedConfig.set("anticheat.enabled", true);
        simplifiedConfig.set("anticheat.reach.base-reach", 3.05);
        assertFalse(NoLag.migrateAntiCheatSettings(simplifiedConfig));
        assertFalse(simplifiedConfig.contains("anticheat.config-version", true));

        YamlConfiguration legacyV1Config = new YamlConfiguration();
        legacyV1Config.set("anticheat.enabled", true);
        legacyV1Config.set("anticheat.config-version", 1);
        legacyV1Config.set("anticheat.auto-totem.packet.minimum-click-packets", 3);
        legacyV1Config.set("anticheat.auto-totem.packet.window-ms", 120);
        legacyV1Config.set("anticheat.auto-totem.detection.maximum-refill-delay-ms", 120);
        legacyV1Config.set("anticheat.auto-totem.detection.instant-refill-delay-ms", 60);
        legacyV1Config.set("anticheat.auto-totem.detection.required-confirmations", 2);
        legacyV1Config.set("anticheat.auto-totem.detection.confirmation-window-ms", 90000);
        assertTrue(NoLag.migrateAntiCheatSettings(legacyV1Config));
        assertEquals(2, legacyV1Config.getInt("anticheat.config-version"));
        assertEquals(2, legacyV1Config.getInt("anticheat.auto-totem.packet.minimum-click-packets"));
        assertEquals(750, legacyV1Config.getInt("anticheat.auto-totem.packet.window-ms"));
        assertEquals(1000, legacyV1Config.getInt("anticheat.auto-totem.detection.maximum-refill-delay-ms"));
        assertEquals(350, legacyV1Config.getInt("anticheat.auto-totem.detection.instant-refill-delay-ms"));
        assertEquals(3, legacyV1Config.getInt("anticheat.auto-totem.detection.required-confirmations"));
        assertEquals(30000, legacyV1Config.getInt("anticheat.auto-totem.detection.confirmation-window-ms"));
    }

    @Test
    void trimStepsAdvanceCursorPastThrowingModuleSoSubsequentStepsStillRun() {
        List<String> executedOrder = new java.util.ArrayList<>();
        List<NoLag.TrimStep> steps = List.of(
                new NoLag.TrimStep("First", () -> {
                    executedOrder.add("First");
                    return 1;
                }),
                new NoLag.TrimStep("Broken", () -> {
                    executedOrder.add("Broken");
                    throw new IllegalStateException("simulated failure");
                }),
                new NoLag.TrimStep("Third", () -> {
                    executedOrder.add("Third");
                    return 2;
                })
        );

        NoLag.TrimExecutionState state = new NoLag.TrimExecutionState();
        List<String> failures = new java.util.ArrayList<>();
        int removed = NoLag.runTrimSteps(steps, state, 1_000_000_000L, (name, ex) -> failures.add(name));

        assertEquals(3, removed);
        assertEquals(List.of("First", "Broken", "Third"), executedOrder);
        assertEquals(List.of("Broken"), failures);
        assertEquals(0, state.cursor);

        state.cursor = 1;
        executedOrder.clear();
        int removedZeroBudget = NoLag.runTrimSteps(steps, state, 0L, (name, ex) -> { });
        assertEquals(0, removedZeroBudget);
        assertEquals(List.of("Broken"), executedOrder);
        assertEquals(2, state.cursor);
    }

    @Test
    void nonChunkMigrationsTriggerBackupAndIgnoreEmbeddedDefaults() {
        YamlConfiguration defaults = new YamlConfiguration();
        defaults.set("features.hopper-throttling", true);
        defaults.set("chunk-optimizer.min-chunks", 4);

        YamlConfiguration live = new YamlConfiguration();
        live.setDefaults(defaults);
        List<String> backups = new java.util.ArrayList<>();

        assertFalse(ConfigMigrationService.runAll(live, null, backups::add));
        assertTrue(backups.isEmpty());

        live.set("features.hopper-throttling", false);
        assertTrue(ConfigMigrationService.runAll(live, null, backups::add));
        assertEquals(List.of("migration"), backups);
        assertFalse(live.contains("features.hopper-throttling", true));
    }

    @Test
    void chunkMigrationDoesNotMapHysteresisChunksToHealthyChecksOrNegativeRange() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("chunk-optimizer.hysteresis-chunks", 6);
        config.set("chunk-optimizer.min-chunks", 10);
        config.set("chunk-optimizer.max-chunks", 4);

        List<String> backups = new java.util.ArrayList<>();
        assertTrue(ConfigMigrationService.migrateLegacyChunkSettings(config, null, backups::add));
        assertEquals(List.of("chunk-migration"), backups);
        assertFalse(config.contains("chunk-optimizer.healthy-checks-to-recover", true));
        assertFalse(config.contains("chunk-optimizer.max-view-reduction", true));
    }

    @Test
    void charsetFallbackReadsNonUtf8ConfigWithoutMalformedInputException() throws Exception {
        Path tempDir = Files.createTempDirectory("nolag-charset-test-");
        try {
            Path configPath = tempDir.resolve("config.yml");
            byte[] ansiBytes = new byte[]{
                    '#', ' ', (byte) 0xFE, (byte) 0xFD, '\n',
                    's', 'e', 't', 't', 'i', 'n', 'g', 's', ':', '\n',
                    ' ', ' ', 'd', 'e', 'b', 'u', 'g', ':', ' ', 'f', 'a', 'l', 's', 'e', '\n'
            };
            Files.write(configPath, ansiBytes);

            String decoded = ConfigIOStore.readStringWithCharsetFallback(configPath, null);
            assertTrue(decoded.contains("debug: false"));

            Path missingConfig = tempDir.resolve("missing.yml");
            ConfigIOStore store = new ConfigIOStore();
            String missingResult = store.readOrCreateConfigString(missingConfig.toFile(), () -> null, null);
            assertEquals("", missingResult);
            assertFalse(Files.exists(missingConfig));
        } finally {
            try (var stream = Files.walk(tempDir)) {
                for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    @Test
    void reloadLockBlocksConcurrentAcquisitionUntilReleasedOrStale() {
        AtomicReference<NoLag.ReloadLock> lockRef = new AtomicReference<>();
        AtomicLong sequence = new AtomicLong();

        NoLag.ReloadLock first = NoLag.tryAcquireReloadLock(lockRef, sequence, 1_000_000_000L, 30_000_000_000L);
        assertNotNull(first);
        assertNull(NoLag.tryAcquireReloadLock(lockRef, sequence, 2_000_000_000L, 30_000_000_000L));

        NoLag.ReloadLock staleTakeover = NoLag.tryAcquireReloadLock(
                lockRef, sequence, 32_000_000_000L, 30_000_000_000L);
        assertNotNull(staleTakeover);
        assertFalse(first.equals(lockRef.get()));
    }
}

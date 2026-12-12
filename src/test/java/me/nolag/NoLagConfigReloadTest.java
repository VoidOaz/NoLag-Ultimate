package me.nolag;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}

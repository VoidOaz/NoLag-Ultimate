package me.nolag.text;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

class AdventureTextTest {

    @Test
    void deserializesAndCachesComponentsWithoutBlocking() {
        Component first = AdventureText.deserialize("&aServer TPS &e20.00");
        Component second = AdventureText.deserialize("&aServer TPS &e20.00");

        assertSame(first, second);
        assertEquals("Server TPS 20.00", AdventureText.plain(first));
    }

    @Test
    void escapeLegacyStripsCodesAndBungeeHexWithoutZeroWidthSpaces() {
        assertEquals("Admin Ben & Jerry",
                AdventureText.escapeLegacy("&aAdmin Ben & \u00a7c&#123456Jerry"));
        assertEquals("Gradient Name",
                AdventureText.escapeLegacy("&x&f&f&0&0&a&aGradient \u00a7x\u00a71\u00a72\u00a73\u00a74\u00a75\u00a76Name"));
        assertEquals("", AdventureText.escapeLegacy(null));
        assertEquals("", AdventureText.escapeLegacy(""));
    }

    @Test
    void clearCacheDropsPreviousComponentInstances() {
        Component before = AdventureText.deserialize("&eCached &fMessage");
        AdventureText.clearCache();
        Component after = AdventureText.deserialize("&eCached &fMessage");
        assertNotSame(before, after);
        assertEquals("Cached Message", AdventureText.plain(after));
    }

    @Test
    void deserializesBungeeHexAlongsideMiniMessageTags() {
        Component mixedAmpersand = AdventureText.deserialize("<gray>Alert &x&f&f&0&0&a&aFast");
        assertEquals("Alert Fast", AdventureText.plain(mixedAmpersand));
        assertEquals("\u00a77Alert \u00a7x\u00a7f\u00a7f\u00a70\u00a70\u00a7a\u00a7aFast",
                AdventureText.legacySection(mixedAmpersand));

        Component mixedSection = AdventureText.deserialize("\u00a7x\u00a71\u00a72\u00a73\u00a74\u00a75\u00a76<bold>Done");
        assertEquals("Done", AdventureText.plain(mixedSection));
        assertEquals("\u00a7x\u00a71\u00a72\u00a73\u00a74\u00a75\u00a76\u00a7lDone",
                AdventureText.legacySection(mixedSection));
    }

    @Test
    void evictsLeastRecentlyUsedEntriesAndPreservesHotEntries() {
        AdventureText.clearCache();
        String hotKey = "&aHot Cache Entry";
        String coldKey = "&7Cold Cache Entry";

        Component hotFirst = AdventureText.deserialize(hotKey);
        Component coldFirst = AdventureText.deserialize(coldKey);

        for (int i = 0; i < 600; i++) {
            if (i % 100 == 0) {
                assertSame(hotFirst, AdventureText.deserialize(hotKey));
            }
            AdventureText.deserialize("&fFiller Entry " + i);
        }

        assertSame(hotFirst, AdventureText.deserialize(hotKey));
        assertNotSame(coldFirst, AdventureText.deserialize(coldKey));
        AdventureText.clearCache();
    }
}

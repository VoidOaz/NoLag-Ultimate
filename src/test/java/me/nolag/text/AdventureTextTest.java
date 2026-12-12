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
}

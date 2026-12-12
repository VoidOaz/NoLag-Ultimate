package me.nolag.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionCheckerTest {

    @Test
    void parsesPlainAndPrefixedVersions() {
        assertArrayEquals(new int[]{1, 21, 8}, VersionChecker.parseVersion("1.21.8"));
        assertArrayEquals(new int[]{1, 21, 0}, VersionChecker.parseVersion("1.21"));
        assertArrayEquals(new int[]{1, 21, 9}, VersionChecker.parseVersion("1.21.9-R0.1-SNAPSHOT"));
    }

    @Test
    void unknownVersionsParseToSentinel() {
        assertArrayEquals(new int[]{-1, -1, -1}, VersionChecker.parseVersion("Unknown"));
        assertArrayEquals(new int[]{-1, -1, -1}, VersionChecker.parseVersion(""));
        assertArrayEquals(new int[]{-1, -1, -1}, VersionChecker.parseVersion(null));
    }

    @Test
    void supportBoundariesAreExclusiveOfUnverifiedPatches() {
        assertTrue(VersionChecker.isVersionSupported("1.21"));
        assertTrue(VersionChecker.isVersionSupported("1.21.8"));
        assertFalse(VersionChecker.isVersionSupported("1.21.9"));
        assertFalse(VersionChecker.isVersionSupported("1.20.4"));
        assertTrue(VersionChecker.isVersionInSupportedFamily(1, 21, 9));
        assertTrue(VersionChecker.isVersionInSupportedFamily(26, 0, 0));
        assertFalse(VersionChecker.isVersionInSupportedFamily(1, 20, 4));
        assertFalse(VersionChecker.isVersionInSupportedFamily(1, 22, 0));
    }

    @Test
    void supportedVersionSetMatchesRangeConstants() {
        var versions = VersionChecker.getSupportedVersions();
        assertTrue(versions.contains("1.21"));
        assertTrue(versions.contains("1.21.8"));
        assertFalse(versions.contains("1.21.9"));
        for (String version : versions) {
            assertTrue(VersionChecker.isVersionSupported(version));
        }
    }
}

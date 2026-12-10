package me.nolag.modules.netty;

import me.nolag.NoLag;
import me.nolag.version.VersionChecker;

import java.util.logging.Logger;

final class NettyAdapterFactory {

    enum AdapterProfile {
        PAPER_1_21_VERIFIED,
        PAPER_1_21_COMPATIBLE,
        GENERIC_REFLECTIVE_FALLBACK
    }

    private NettyAdapterFactory() {
    }

    static AdapterProfile selectProfile(int major, int minor, int patch) {
        if (major == VersionChecker.SUPPORTED_MAJOR
                && minor == VersionChecker.SUPPORTED_MINOR
                && patch >= VersionChecker.MIN_VERIFIED_PATCH
                && patch <= VersionChecker.MAX_VERIFIED_PATCH) {
            return AdapterProfile.PAPER_1_21_VERIFIED;
        }
        if (VersionChecker.isVersionInSupportedFamily(major, minor, patch)
                || (major == 26 && minor >= 0 && patch >= 0)) {
            return AdapterProfile.PAPER_1_21_COMPATIBLE;
        }
        return AdapterProfile.GENERIC_REFLECTIVE_FALLBACK;
    }

    static NettyServerAdapter create(NoLag plugin, Logger logger, VersionChecker versionChecker) {
        int major = versionChecker != null ? versionChecker.getMajor() : -1;
        int minor = versionChecker != null ? versionChecker.getMinor() : -1;
        int patch = versionChecker != null ? versionChecker.getPatch() : -1;
        String versionLabel = versionChecker != null ? versionChecker.getServerVersionString() : "Unknown";

        AdapterProfile profile = selectProfile(major, minor, patch);
        if (logger != null) {
            switch (profile) {
                case PAPER_1_21_VERIFIED ->
                        logger.fine("[NoLag-Netty] Verified Paper 1.21 target " + versionLabel
                                + "; using the reflective Netty adapter.");
                case PAPER_1_21_COMPATIBLE ->
                        logger.info("[NoLag-Netty] 1.21.x/26.x compatible target " + versionLabel
                                + "; using the reflective Netty adapter (not independently verified).");
                case GENERIC_REFLECTIVE_FALLBACK ->
                        logger.warning("[NoLag-Netty] Server version " + versionLabel
                                + " is outside supported 1.21.x / 26.x targets; attempting the reflective Netty adapter.");
            }
        }
        return new Paper1218NettyAdapter(plugin, logger);
    }
}

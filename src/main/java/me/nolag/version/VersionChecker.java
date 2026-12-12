package me.nolag.version;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Bukkit;

public final class VersionChecker {

    private static final Pattern VERSION_PATTERN =
            Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?$");

    private static final Pattern VERSION_SEARCH_PATTERN =
            Pattern.compile("\\b\\d+\\.\\d+(?:\\.\\d+)?\\b");

    public static final int SUPPORTED_MAJOR = 1;
    public static final int SUPPORTED_MINOR = 21;
    public static final int MIN_VERIFIED_PATCH = 0;
    public static final int MAX_VERIFIED_PATCH = 8;

    private static final Set<String> SUPPORTED_VERSIONS = buildSupportedVersions();

    private static Set<String> buildSupportedVersions() {
        Set<String> versions = new LinkedHashSet<>();
        for (int patch = MIN_VERIFIED_PATCH; patch <= MAX_VERIFIED_PATCH; patch++) {
            versions.add(patch == 0
                    ? SUPPORTED_MAJOR + "." + SUPPORTED_MINOR
                    : SUPPORTED_MAJOR + "." + SUPPORTED_MINOR + "." + patch);
        }
        return Collections.unmodifiableSet(versions);
    }

    private final String serverVersionString;
    private final int major;
    private final int minor;
    private final int patch;
    private final boolean supported;

    public VersionChecker() {
        this.serverVersionString = detectVersionString();

        int[] parsed = parseVersion(serverVersionString);

        this.major = parsed[0];
        this.minor = parsed[1];
        this.patch = parsed[2];

        this.supported = checkSupported(major, minor, patch);
    }

    private static String detectVersionString() {

        try {
            String version = Bukkit.getMinecraftVersion();
            if (version != null && !version.isBlank()) {
                return version.trim();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }

        try {
            String version = Bukkit.getBukkitVersion();
            if (version != null && !version.isBlank()) {
                Matcher matcher = VERSION_SEARCH_PATTERN.matcher(version);
                if (matcher.find()) {
                    return matcher.group();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }

        try {
            String version = Bukkit.getVersion();
            if (version != null && !version.isBlank()) {
                Matcher matcher = VERSION_SEARCH_PATTERN.matcher(version);
                if (matcher.find()) {
                    return matcher.group();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }

        return "Unknown";
    }

    public static int[] parseVersion(String version) {
        if (version == null || version.isBlank()) {
            return new int[]{-1, -1, -1};
        }

        Matcher matcher = VERSION_PATTERN.matcher(version.trim());
        if (!matcher.matches()) {
            Matcher searchMatcher = VERSION_SEARCH_PATTERN.matcher(version.trim());
            if (!searchMatcher.find()) {
                return new int[]{-1, -1, -1};
            }
            matcher = VERSION_PATTERN.matcher(searchMatcher.group());
            if (!matcher.matches()) {
                return new int[]{-1, -1, -1};
            }
        }

        try {
            int major = Integer.parseInt(matcher.group(1));
            int minor = Integer.parseInt(matcher.group(2));
            int patch = matcher.group(3) != null
                    ? Integer.parseInt(matcher.group(3))
                    : 0;

            return new int[]{major, minor, patch};
        } catch (NumberFormatException ignored) {
            return new int[]{-1, -1, -1};
        }
    }

    private static boolean checkSupported(int major, int minor, int patch) {
        return major == SUPPORTED_MAJOR && minor == SUPPORTED_MINOR
                && patch >= MIN_VERIFIED_PATCH && patch <= MAX_VERIFIED_PATCH;
    }

    public boolean isSupported() {
        return supported;
    }

    public boolean isSupportedFamily() {
        return isVersionInSupportedFamily(major, minor, patch);
    }

    public static boolean isVersionInSupportedFamily(int major, int minor, int patch) {
        return (major == SUPPORTED_MAJOR && minor == SUPPORTED_MINOR && patch >= MIN_VERIFIED_PATCH)
                || (major == 26 && minor >= 0 && patch >= 0);
    }

    public static String resolveAdapterProfile(int major, int minor, int patch) {
        if (checkSupported(major, minor, patch)) {
            return "paper-1.21-verified";
        }
        if (isVersionInSupportedFamily(major, minor, patch)) {
            return "paper-1.21-compatible";
        }
        return "reflective-fallback";
    }

    public boolean isSupported(boolean nettyAdapterAvailable) {
        return supported && nettyAdapterAvailable;
    }

    public static boolean isVersionSupported(String version) {
        int[] parsed = parseVersion(version);
        return checkSupported(parsed[0], parsed[1], parsed[2]);
    }

    public static Set<String> getSupportedVersions() {
        return SUPPORTED_VERSIONS;
    }

    public String getServerVersionString() {
        return serverVersionString;
    }

    public String getFormattedVersion() {
        if (major < 0 || minor < 0 || patch < 0) {
            return "Unknown";
        }

        if (patch == 0) {
            return String.format(
                    Locale.ROOT,
                    "%d.%d",
                    major,
                    minor
            );
        }

        return String.format(
                Locale.ROOT,
                "%d.%d.%d",
                major,
                minor,
                patch
        );
    }

    public int getMajor() {
        return major;
    }

    public int getMinor() {
        return minor;
    }

    public int getPatch() {
        return patch;
    }

}

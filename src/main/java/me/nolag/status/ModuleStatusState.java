package me.nolag.status;

/**
 * Resolved state of one module, plus the presentation data every consumer needs.
 *
 * <p>Consumers must not write their own switch over the constants: use {@link #label()} and
 * {@link #legacyColor()}. A new constant then never breaks an existing caller.</p>
 */
public enum ModuleStatusState {
    ACTIVE("Active", "&a"),
    DISABLED_BY_CONFIGURATION("Disabled by configuration", "&7"),
    UNSUPPORTED_ON_FOLIA("Unsupported on Folia", "&c"),
    TEMPORARILY_UNAVAILABLE("Temporarily unavailable", "&e"),
    MISSING_DEPENDENCY("Missing dependency", "&6");

    private final String label;
    private final String legacyColor;

    ModuleStatusState(String label, String legacyColor) {
        this.label = label;
        this.legacyColor = legacyColor;
    }

    public String label() {
        return label;
    }

    public String legacyColor() {
        return legacyColor;
    }

    /**
     * Input for {@link #resolve(StatusInput)}. A record keeps the four side-by-side booleans
     * from being swapped silently by a caller.
     */
    public record StatusInput(boolean configured, boolean unsupportedOnFolia, boolean available,
                              boolean missingDependency, boolean folia) {
    }

    static ModuleStatusState resolve(StatusInput input) {
        if (input == null) {
            return TEMPORARILY_UNAVAILABLE;
        }
        if (!input.configured()) {
            return DISABLED_BY_CONFIGURATION;
        }
        if (input.folia() && input.unsupportedOnFolia()) {
            return UNSUPPORTED_ON_FOLIA;
        }
        if (input.missingDependency()) {
            return MISSING_DEPENDENCY;
        }
        return input.available() ? ACTIVE : TEMPORARILY_UNAVAILABLE;
    }
}

package me.nolag.status;

import me.nolag.status.ModuleStatusState.StatusInput;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModuleStatusStateTest {

    @Test
    void resolvesPrecedenceOrderCorrectly() {
        assertEquals(ModuleStatusState.TEMPORARILY_UNAVAILABLE,
                ModuleStatusState.resolve(null));
        assertEquals(ModuleStatusState.DISABLED_BY_CONFIGURATION,
                ModuleStatusState.resolve(new StatusInput(false, true, true, true)));
        assertEquals(ModuleStatusState.UNSUPPORTED_ON_FOLIA,
                ModuleStatusState.resolve(new StatusInput(true, true, true, true)));
        assertEquals(ModuleStatusState.MISSING_DEPENDENCY,
                ModuleStatusState.resolve(new StatusInput(true, false, false, true)));
        assertEquals(ModuleStatusState.ACTIVE,
                ModuleStatusState.resolve(new StatusInput(true, false, true, false)));
        assertEquals(ModuleStatusState.TEMPORARILY_UNAVAILABLE,
                ModuleStatusState.resolve(new StatusInput(true, false, false, false)));
    }
}

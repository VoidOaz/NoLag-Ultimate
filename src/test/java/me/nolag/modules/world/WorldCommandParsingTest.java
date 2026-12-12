package me.nolag.modules.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldCommandParsingTest {

    @Test
    void parsesMultiverseCommandsWithFlagsBeforeWorldName() {
        WorldOptimizationModule.ParsedCommand withFlag =
                WorldOptimizationModule.parseMultiverseCommand("/mv create --world foo NORMAL");
        assertTrue(withFlag.multiverseCommand());
        assertFalse(withFlag.confirmation());
        assertEquals(WorldOptimizationModule.OperationType.CREATE, withFlag.type());
        assertEquals("foo", withFlag.worldName());

        WorldOptimizationModule.ParsedCommand withEqualsFlag =
                WorldOptimizationModule.parseMultiverseCommand("/mv load --world=nether_hub");
        assertEquals(WorldOptimizationModule.OperationType.LOAD, withEqualsFlag.type());
        assertEquals("nether_hub", withEqualsFlag.worldName());

        WorldOptimizationModule.ParsedCommand aliasWithShortFlag =
                WorldOptimizationModule.parseMultiverseCommand("/mvimport -n custom_end END");
        assertEquals(WorldOptimizationModule.OperationType.IMPORT, aliasWithShortFlag.type());
        assertEquals("custom_end", aliasWithShortFlag.worldName());
    }

    @Test
    void treatsReadOnlyAndConfirmCommandsProperly() {
        WorldOptimizationModule.ParsedCommand info =
                WorldOptimizationModule.parseMultiverseCommand("/mv info");
        assertTrue(info.multiverseCommand());
        assertFalse(info.confirmation());
        assertNull(info.type());
        assertEquals("", info.worldName());

        WorldOptimizationModule.ParsedCommand confirmRoot =
                WorldOptimizationModule.parseMultiverseCommand("/mvconfirm");
        assertTrue(confirmRoot.multiverseCommand());
        assertTrue(confirmRoot.confirmation());

        WorldOptimizationModule.ParsedCommand confirmSub =
                WorldOptimizationModule.parseMultiverseCommand("/multiverse confirm");
        assertTrue(confirmSub.multiverseCommand());
        assertTrue(confirmSub.confirmation());
    }
}

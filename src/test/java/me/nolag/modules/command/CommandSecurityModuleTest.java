package me.nolag.modules.command;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandSecurityModuleTest {

    @Test
    void extractCommandTokenLowercasesAndDropsSlashAndArguments() {
        assertEquals("gamemode", CommandSecurityModule.extractCommandToken("  /GAMEMODE creative"));
        assertEquals("op", CommandSecurityModule.extractCommandToken("//op player"));
        assertEquals("", CommandSecurityModule.extractCommandToken("   "));
        assertEquals("", CommandSecurityModule.extractCommandToken("///"));
        assertEquals("", CommandSecurityModule.extractCommandToken(null));
    }

    @Test
    void hasArgumentWhitespaceIgnoresLeadingSlashes() {
        assertFalse(CommandSecurityModule.hasArgumentWhitespace("/tps"));
        assertFalse(CommandSecurityModule.hasArgumentWhitespace("//tps"));
        assertTrue(CommandSecurityModule.hasArgumentWhitespace("/tps now"));
        assertTrue(CommandSecurityModule.hasArgumentWhitespace("  /tps now"));
        assertFalse(CommandSecurityModule.hasArgumentWhitespace(null));
    }

    @Test
    void matchesBlockedTargetAcrossNamespaceAndAliases() {
        Set<String> blocked = Set.of("gamemode", "worldedit:set");
        assertTrue(CommandSecurityModule.matchesBlockedTarget(
                "minecraft:gamemode", "gamemode", List.of("gm"), "minecraft", blocked));
        assertTrue(CommandSecurityModule.matchesBlockedTarget(
                "gm", "gamemode", List.of("gm"), "minecraft", blocked));
        assertFalse(CommandSecurityModule.matchesBlockedTarget(
                "tps", "tps", List.of(), "minecraft", blocked));
    }

    @Test
    void emptyBlockListNeverMatches() {
        assertFalse(CommandSecurityModule.matchesBlockedTarget(
                "gamemode", "gamemode", List.of(), "minecraft", Set.of()));
        assertFalse(CommandSecurityModule.matchesBlockedTarget(
                "gamemode", "gamemode", List.of(), "minecraft", null));
    }
}

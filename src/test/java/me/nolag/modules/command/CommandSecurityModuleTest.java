package me.nolag.modules.command;

import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void extractCommandChainTokensUnwrapsExecuteRunWithoutFalsePositives() {
        assertEquals(
                List.of("minecraft:execute", "fill"),
                CommandSecurityModule.extractCommandChainTokens("/minecraft:execute as @a run /fill ~ ~ ~ ~1 ~1 ~1 stone"));
        assertEquals(
                List.of("execute", "execute", "calc"),
                CommandSecurityModule.extractCommandChainTokens("/execute as @p run execute at @s run //calc 1+1"));
        assertEquals(
                List.of("execute", "setblock"),
                CommandSecurityModule.extractCommandChainTokens("/execute if score @s run matches 1 run setblock 0 0 0 air"));
        assertEquals(
                List.of("execute", "say"),
                CommandSecurityModule.extractCommandChainTokens("/execute run say hello run fill"));
        assertEquals(
                List.of("say"),
                CommandSecurityModule.extractCommandChainTokens("/say hello run fill"));
    }

    @Test
    void detectsTabCompletionImmediatelyAfterExecuteRun() {
        assertTrue(CommandSecurityModule.isCompletingExecuteRunCommand("/execute run "));
        assertTrue(CommandSecurityModule.isCompletingExecuteRunCommand("/minecraft:execute as @s run fi"));
        assertTrue(CommandSecurityModule.isCompletingExecuteRunCommand("/execute run execute as @s run "));
        assertFalse(CommandSecurityModule.isCompletingExecuteRunCommand("/execute run say "));
        assertFalse(CommandSecurityModule.isCompletingExecuteRunCommand("/say run "));
    }

    @Test
    void clampGlidingVelocityLimitsSpeedWithoutDroppingPlayer() {
        assertNull(CommandSecurityModule.clampGlidingVelocity(0.2, -0.1, 0.2, 0.45, 0.12));

        Vector clamped = CommandSecurityModule.clampGlidingVelocity(1.5, 0.9, 0.0, 0.45, 0.12);
        assertNotNull(clamped);
        assertEquals(0.45, Math.hypot(clamped.getX(), clamped.getZ()), 1e-6);
        assertEquals(0.12, clamped.getY(), 1e-6);

        Vector nonFinite = CommandSecurityModule.clampGlidingVelocity(Double.NaN, 0.0, 0.0, 0.45, 0.12);
        assertNotNull(nonFinite);
        assertEquals(0.0, nonFinite.getX(), 1e-6);
        assertEquals(0.0, nonFinite.getY(), 1e-6);
        assertEquals(0.0, nonFinite.getZ(), 1e-6);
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

    @Test
    void adminNotificationsAreThrottledWithinCooldownWindow() {
        AtomicLong lastSent = new AtomicLong(Long.MIN_VALUE);
        long cooldown = 2_000L;

        assertTrue(CommandSecurityModule.shouldBroadcastAdminNotify(lastSent, 10_000L, cooldown));
        assertFalse(CommandSecurityModule.shouldBroadcastAdminNotify(lastSent, 10_500L, cooldown));
        assertFalse(CommandSecurityModule.shouldBroadcastAdminNotify(lastSent, 11_999L, cooldown));
        assertTrue(CommandSecurityModule.shouldBroadcastAdminNotify(lastSent, 12_000L, cooldown));
        assertFalse(CommandSecurityModule.shouldBroadcastAdminNotify(lastSent, 12_100L, cooldown));
    }
}

package me.nolag.modules.command;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.nolag.NoLag;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.server.TabCompleteEvent;

public final class CommandSecurityModule implements Listener {

    private final NoLag plugin;
    private final Map<UUID, Long> lastCommandWarningTime = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastElytraWarningTime = new ConcurrentHashMap<>();

    private volatile boolean commandFilterEnabled = true;
    private volatile boolean notifyAdmins = true;
    private volatile String commandFilterMessage = "&cThis command is restricted due to lag risk!";
    private volatile String adminNotifyMessage = "&e[NoLag] Player &c{player} &etried to use restricted command: &c/{command}";
    private volatile Set<String> blockedCommands = Set.of();

    private volatile boolean elytraProtectionEnabled = true;
    private volatile double elytraTpsThreshold = 15.0;
    private volatile String elytraMessage = "&cElytra is disabled due to low server performance! (TPS: {tps})";
    private volatile String messagePrefix = "&8[&6NoLag&8] &r";

    public CommandSecurityModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.commandFilterEnabled = cfg.getBoolean("advanced-optimization.command-filter.enabled", true);
        this.notifyAdmins = cfg.getBoolean("advanced-optimization.command-filter.notify-admins", true);
        this.commandFilterMessage = cfg.getString(
                "advanced-optimization.command-filter.message",
                "&cThis command is restricted due to lag risk!"
        );
        this.adminNotifyMessage = cfg.getString(
                "advanced-optimization.command-filter.admin-notify-message",
                "&e[NoLag] Player &c{player} &etried to use restricted command: &c/{command}"
        );

        Set<String> updatedCommands = new java.util.HashSet<>();
        List<String> rawBlocked = cfg.getStringList("advanced-optimization.command-filter.blocked-commands");
        for (String cmd : rawBlocked) {
            if (cmd != null && !cmd.isBlank()) {
                String clean = cmd.trim().toLowerCase(Locale.ROOT).replaceFirst("^/+", "");
                if (!clean.isBlank() && !clean.contains(" ")) updatedCommands.add(clean);
            }
        }
        this.blockedCommands = Set.copyOf(updatedCommands);

        this.elytraProtectionEnabled = cfg.getBoolean("advanced-optimization.elytra-protection.enabled", true);
        double configuredElytraTps = cfg.getDouble("advanced-optimization.elytra-protection.tps-threshold", 15.0);
        this.elytraTpsThreshold = Double.isFinite(configuredElytraTps)
                ? Math.max(1.0, Math.min(20.0, configuredElytraTps)) : 15.0;
        this.elytraMessage = cfg.getString(
                "advanced-optimization.elytra-protection.message",
                "&cElytra is disabled due to low server performance! (TPS: {tps})"
        );
        String prefix = cfg.getString("messages.prefix", "&8[&6NoLag&8] &r");
        this.messagePrefix = prefix == null ? "&8[&6NoLag&8] &r" : prefix;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        lastCommandWarningTime.remove(id);
        lastElytraWarningTime.remove(id);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerCommandSend(PlayerCommandSendEvent event) {
        if (!commandFilterEnabled || event == null) {
            return;
        }
        Player player = event.getPlayer();
        if (player == null || hasCommandFilterBypass(player)) {
            return;
        }
        Collection<String> commands = event.getCommands();
        if (commands != null && !commands.isEmpty()) {
            commands.removeIf(this::isCommandBlocked);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTabComplete(TabCompleteEvent event) {
        if (!commandFilterEnabled || event == null) {
            return;
        }
        CommandSender sender = event.getSender();
        if (!(sender instanceof Player player) || hasCommandFilterBypass(player)) {
            return;
        }

        String buffer = event.getBuffer();
        if (buffer == null || buffer.isBlank()) {
            return;
        }

        String trimmedLeading = buffer.stripLeading();
        if (!trimmedLeading.startsWith("/")) {
            return;
        }

        String cmdToken = extractCommandToken(trimmedLeading);
        if (hasArgumentWhitespace(trimmedLeading)) {
            if (!cmdToken.isEmpty() && isCommandBlocked(cmdToken)) {
                event.setCancelled(true);
                List<String> completions = event.getCompletions();
                if (completions != null) {
                    completions.clear();
                }
            }
            return;
        }

        List<String> completions = event.getCompletions();
        if (completions != null && !completions.isEmpty()) {
            completions.removeIf(this::isCommandBlocked);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        if (!commandFilterEnabled) {
            return;
        }

        Player player = event.getPlayer();
        if (hasCommandFilterBypass(player)) {
            return;
        }

        String raw = event.getMessage().trim().toLowerCase(Locale.ROOT);
        if (!raw.startsWith("/")) {
            return;
        }

        String cmdOnly = extractCommandToken(raw);
        if (cmdOnly.isEmpty()) {
            return;
        }

        if (isCommandBlocked(cmdOnly)) {
            event.setCancelled(true);
            notifyBlockedCommand(player, cmdOnly);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        if (!commandFilterEnabled || event == null) {
            return;
        }
        CommandSender sender = event.getSender();
        if (sender == null || sender instanceof ConsoleCommandSender
                || sender instanceof RemoteConsoleCommandSender
                || sender instanceof BlockCommandSender) {
            return;
        }
        if (sender instanceof Player player && hasCommandFilterBypass(player)) {
            return;
        }

        String cmdOnly = extractCommandToken(event.getCommand());
        if (!cmdOnly.isEmpty() && isCommandBlocked(cmdOnly)) {
            event.setCancelled(true);
            plugin.getLogger().warning("[CommandFilter] Blocked restricted server command /"
                    + cmdOnly + " from " + sender.getName());
        }
    }

    private boolean hasCommandFilterBypass(Player player) {
        return player.hasPermission("nolag.unsafe.bypass") || player.hasPermission("nolag.commandfilter.bypass");
    }

    private void notifyBlockedCommand(Player player, String cmdOnly) {
        long now = System.currentTimeMillis();
        Long lastWarn = lastCommandWarningTime.get(player.getUniqueId());
        boolean sendWarning = (lastWarn == null || (now - lastWarn) > 1500L);

        if (!sendWarning) {
            return;
        }

        lastCommandWarningTime.put(player.getUniqueId(), now);
        player.sendMessage(AdventureText.prefixed(messagePrefix, commandFilterMessage));

        plugin.getLogger().warning("[CommandFilter] Blocked restricted command /" + cmdOnly + " by " + player.getName());
        if (!notifyAdmins) {
            return;
        }

        String template = adminNotifyMessage == null
                ? "&e[NoLag] Player &c{player} &etried to use restricted command: &c/{command}"
                : adminNotifyMessage;
        Component formatted = AdventureText.deserialize(template)
                .replaceText(builder -> builder.matchLiteral("{player}")
                        .replacement(Component.text(player.getName())))
                .replaceText(builder -> builder.matchLiteral("{command}")
                        .replacement(Component.text(cmdOnly)));

        var scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        Runnable notifyOnlineAdmins = () -> {
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (online == null) continue;
                Runnable notifyPlayer = () -> {
                    if (online.isOnline() && online.hasPermission("nolag.commandfilter.notify")) {
                        online.sendMessage(formatted);
                    }
                };
                if (folia) {
                    scheduler.runEntity(online, notifyPlayer);
                } else {
                    notifyPlayer.run();
                }
            }
        };
        if (folia) {
            scheduler.runGlobal(notifyOnlineAdmins);
        } else {
            notifyOnlineAdmins.run();
        }
    }

    private boolean isCommandBlocked(String rawCommand) {
        Set<String> blocked = blockedCommands;
        if (blocked.isEmpty() || rawCommand == null) {
            return false;
        }
        String cmdOnly = normalizeCommandToken(rawCommand);
        if (cmdOnly.isEmpty()) {
            return false;
        }
        if (blocked.contains(cmdOnly)) {
            return true;
        }
        String strippedCmd = stripCommandNamespace(cmdOnly);
        if (!strippedCmd.isEmpty() && blocked.contains(strippedCmd)) {
            return true;
        }

        Command target = resolveRegisteredCommand(cmdOnly, strippedCmd);
        if (target == null) {
            return false;
        }
        String pluginNamespace = (target instanceof PluginCommand pluginCmd && pluginCmd.getPlugin() != null)
                ? pluginCmd.getPlugin().getName()
                : null;
        return matchesBlockedTarget(cmdOnly, target.getName(), target.getAliases(), pluginNamespace, blocked);
    }

    private static Command resolveRegisteredCommand(String cmdOnly, String strippedCmd) {
        CommandMap commandMap = safeCommandMap();
        if (commandMap == null) {
            return null;
        }
        Command target = commandMap.getCommand(cmdOnly);
        if (target == null && !strippedCmd.isEmpty()) {
            target = commandMap.getCommand(strippedCmd);
        }
        return target;
    }

    private static CommandMap safeCommandMap() {
        try {
            return Bukkit.getServer() == null ? null : Bukkit.getCommandMap();
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onElytraFly(EntityToggleGlideEvent event) {
        if (!elytraProtectionEnabled) {
            return;
        }

        if (event.getEntity() instanceof Player player && event.isGliding()) {
            enforceElytraProtection(player, event::setCancelled);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!elytraProtectionEnabled || !event.hasChangedPosition()) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isGliding()) {
            enforceElytraProtection(player, null);
        }
    }

    private void enforceElytraProtection(Player player, java.util.function.Consumer<Boolean> canceller) {
        if (player.hasPermission("nolag.elytra.bypass")) {
            return;
        }

        var tpsMonitor = plugin.getTPSMonitor();
        if (tpsMonitor == null) {
            return;
        }
        double currentTPS = tpsMonitor.getTPS();
        if (Double.isFinite(currentTPS) && currentTPS < elytraTpsThreshold) {
            if (canceller != null) {
                canceller.accept(true);
            }

            long now = System.currentTimeMillis();
            Long lastWarn = lastElytraWarningTime.get(player.getUniqueId());
            if (lastWarn == null || (now - lastWarn) > 3000L) {
                lastElytraWarningTime.put(player.getUniqueId(), now);
                String msg = elytraMessage.replace("{tps}", String.format(Locale.ROOT, "%.1f", currentTPS));
                player.sendMessage(AdventureText.prefixed(messagePrefix, msg));
            }
        }
    }

    public static String stripCommandNamespace(String cmdOnly) {
        if (cmdOnly == null || cmdOnly.isEmpty()) {
            return "";
        }
        int colonIndex = cmdOnly.lastIndexOf(':');
        String strippedCmd = colonIndex >= 0 ? cmdOnly.substring(colonIndex + 1) : cmdOnly;
        int slashOffset = 0;
        while (slashOffset < strippedCmd.length() && strippedCmd.charAt(slashOffset) == '/') {
            slashOffset++;
        }
        return slashOffset > 0 ? strippedCmd.substring(slashOffset) : strippedCmd;
    }

    static String extractCommandToken(String rawInput) {
        if (rawInput == null || rawInput.isEmpty()) {
            return "";
        }
        String trimmed = rawInput.stripLeading().toLowerCase(Locale.ROOT);
        int start = 0;
        while (start < trimmed.length() && trimmed.charAt(start) == '/') {
            start++;
        }
        if (start >= trimmed.length()) {
            return "";
        }
        int end = start;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) {
            end++;
        }
        return trimmed.substring(start, end);
    }

    static String normalizeCommandToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return "";
        }
        String token = extractCommandToken(rawToken);
        return token;
    }

    static boolean hasArgumentWhitespace(String trimmedLeadingBuffer) {
        if (trimmedLeadingBuffer == null || trimmedLeadingBuffer.isEmpty()) {
            return false;
        }
        int start = 0;
        while (start < trimmedLeadingBuffer.length() && trimmedLeadingBuffer.charAt(start) == '/') {
            start++;
        }
        for (int i = start; i < trimmedLeadingBuffer.length(); i++) {
            if (Character.isWhitespace(trimmedLeadingBuffer.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesBlockedTarget(String cmdOnly,
                                        String commandName,
                                        Collection<String> aliases,
                                        String pluginNamespace,
                                        Set<String> blocked) {
        if (blocked == null || blocked.isEmpty()) {
            return false;
        }
        Set<String> candidates = new LinkedHashSet<>();
        addCommandCandidates(candidates, cmdOnly, pluginNamespace);
        addCommandCandidates(candidates, commandName, pluginNamespace);
        if (aliases != null) {
            for (String alias : aliases) {
                addCommandCandidates(candidates, alias, pluginNamespace);
            }
        }
        for (String candidate : candidates) {
            if (blocked.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static void addCommandCandidates(Set<String> candidates, String raw, String pluginNamespace) {
        String normalized = normalizeCommandToken(raw);
        if (normalized.isEmpty()) {
            return;
        }
        candidates.add(normalized);
        String stripped = stripCommandNamespace(normalized);
        if (!stripped.isEmpty()) {
            candidates.add(stripped);
            if (pluginNamespace != null && !pluginNamespace.isBlank()) {
                candidates.add(pluginNamespace.trim().toLowerCase(Locale.ROOT) + ":" + stripped);
            }
        }
    }
}

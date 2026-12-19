package me.nolag.modules.command;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import me.nolag.NoLag;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.ProxiedCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.server.TabCompleteEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

public final class CommandSecurityModule implements Listener {

    private static final double THROTTLED_ELYTRA_HORIZONTAL_SPEED = 0.45D;
    private static final double THROTTLED_ELYTRA_MAX_UPWARD_SPEED = 0.12D;
    private static final Set<String> EXECUTE_SCORE_OPERATORS = Set.of("matches", "=", "<", ">", "<=", ">=");
    private static final int MAX_EXECUTE_UNWRAP_DEPTH = 16;
    private static final long ADMIN_NOTIFY_COOLDOWN_MILLIS = 2_000L;
    private static final int MAX_BLOCKED_CACHE_SIZE = 2_048;

    private final NoLag plugin;
    private final Map<UUID, Long> lastCommandWarningTime = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastElytraWarningTime = new ConcurrentHashMap<>();
    private final Map<String, Boolean> blockedCommandCache = new ConcurrentHashMap<>();
    private final Set<UUID> pendingElytraCorrections = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastAdminNotifyMillis = new AtomicLong(Long.MIN_VALUE);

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
        this.blockedCommandCache.clear();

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
        pendingElytraCorrections.remove(id);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerCommandSend(PlayerCommandSendEvent event) {
        if (!commandFilterEnabled) {
            return;
        }
        Player player = event.getPlayer();
        if (hasCommandFilterBypass(player)) {
            return;
        }
        Set<String> blocked = blockedCommands;
        if (blocked.isEmpty()) {
            return;
        }
        event.getCommands().removeIf(command -> isCommandBlocked(command, blocked));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTabComplete(TabCompleteEvent event) {
        if (!commandFilterEnabled) {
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

        Set<String> blocked = blockedCommands;
        if (blocked.isEmpty()) {
            return;
        }
        String cmdToken = extractCommandToken(trimmedLeading);
        if (hasArgumentWhitespace(trimmedLeading)) {
            if (!cmdToken.isEmpty() && findBlockedCommand(trimmedLeading) != null) {
                event.setCancelled(true);
                event.getCompletions().clear();
                return;
            }
            if (isCompletingExecuteRunCommand(trimmedLeading)) {
                event.getCompletions().removeIf(command -> isCommandBlocked(command, blocked));
            }
            return;
        }

        event.getCompletions().removeIf(command -> isCommandBlocked(command, blocked));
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

        String raw = event.getMessage().trim();
        if (!raw.startsWith("/")) {
            return;
        }

        String blockedCmd = findBlockedCommand(raw);
        if (blockedCmd != null) {
            event.setCancelled(true);
            notifyBlockedCommand(player, blockedCmd);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        if (!commandFilterEnabled) {
            return;
        }
        CommandSender sender = event.getSender();
        if (isTrustedConsoleOrBypassSender(sender)) {
            return;
        }

        String blockedCmd = findBlockedCommand(event.getCommand());
        if (blockedCmd != null) {
            event.setCancelled(true);
            plugin.getLogger().warning("[CommandFilter] Blocked restricted server command /"
                    + blockedCmd + " from " + sender.getName()
                    + " (" + sender.getClass().getSimpleName() + ")");
        }
    }

    private static boolean isTrustedConsoleOrBypassSender(CommandSender sender) {
        if (sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender) {
            return true;
        }
        if (sender instanceof Player player) {
            return hasCommandFilterBypass(player);
        }
        if (sender instanceof ProxiedCommandSender proxied) {
            CommandSender caller = proxied.getCaller();
            if (caller != null && caller != sender) {
                return isTrustedConsoleOrBypassSender(caller);
            }
            return false;
        }
        return false;
    }

    private static boolean hasCommandFilterBypass(Player player) {
        return player.hasPermission("nolag.commandfilter.bypass");
    }

    private void notifyBlockedCommand(Player player, String cmdOnly) {
        long now = System.currentTimeMillis();
        Long lastWarn = lastCommandWarningTime.get(player.getUniqueId());
        if (lastWarn != null && (now - lastWarn) <= 1500L) {
            return;
        }

        lastCommandWarningTime.put(player.getUniqueId(), now);
        player.sendMessage(AdventureText.prefixed(messagePrefix, commandFilterMessage));

        plugin.getLogger().warning("[CommandFilter] Blocked restricted command /" + cmdOnly + " by " + player.getName());
        if (!notifyAdmins
                || !shouldBroadcastAdminNotify(lastAdminNotifyMillis, now, ADMIN_NOTIFY_COOLDOWN_MILLIS)) {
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

    static boolean shouldBroadcastAdminNotify(AtomicLong lastSentMillis, long nowMillis, long cooldownMillis) {
        long previous = lastSentMillis.get();
        if (previous != Long.MIN_VALUE && nowMillis - previous < cooldownMillis) {
            return false;
        }
        return lastSentMillis.compareAndSet(previous, nowMillis);
    }

    private String findBlockedCommand(String rawInput) {
        if (blockedCommands.isEmpty() || rawInput == null) {
            return null;
        }
        for (String token : extractCommandChainTokens(rawInput)) {
            if (isCommandBlocked(token)) {
                return token;
            }
        }
        return null;
    }

    private boolean isCommandBlocked(String rawCommand) {
        return isCommandBlocked(rawCommand, blockedCommands);
    }

    private boolean isCommandBlocked(String rawCommand, Set<String> blocked) {
        if (blocked.isEmpty() || rawCommand == null) {
            return false;
        }
        String cmdOnly = extractCommandToken(rawCommand);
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
        Boolean cached = blockedCommandCache.get(cmdOnly);
        if (cached != null) {
            return cached;
        }

        Command target = resolveRegisteredCommand(cmdOnly, strippedCmd);
        if (target == null) {
            cacheBlockedResolution(cmdOnly, false);
            return false;
        }
        String pluginNamespace = target instanceof PluginCommand pluginCmd
                ? pluginCmd.getPlugin().getName()
                : null;
        boolean matched = matchesBlockedTarget(cmdOnly, target.getName(), target.getAliases(), pluginNamespace, blocked);
        cacheBlockedResolution(cmdOnly, matched);
        return matched;
    }

    private void cacheBlockedResolution(String key, boolean blocked) {
        if (blockedCommandCache.size() >= MAX_BLOCKED_CACHE_SIZE) {
            blockedCommandCache.clear();
        }
        blockedCommandCache.put(key, blocked);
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
            enforceElytraProtection(player, restricted -> {
                if (!Boolean.TRUE.equals(restricted)) {
                    return;
                }
                UUID playerId = player.getUniqueId();
                if (!pendingElytraCorrections.add(playerId)) {
                    return;
                }
                var scheduler = plugin.getSchedulerAdapter();
                if (scheduler == null) {
                    pendingElytraCorrections.remove(playerId);
                    return;
                }
                var handle = scheduler.runEntity(player, () -> {
                    try {
                        if (!elytraProtectionEnabled || !player.isOnline() || !player.isValid() || !player.isGliding()) {
                            return;
                        }
                        if (isSafeToStopGliding(player)) {
                            player.setGliding(false);
                        } else {
                            Vector velocity = player.getVelocity();
                            Vector clamped = clampGlidingVelocity(
                                    velocity.getX(),
                                    velocity.getY(),
                                    velocity.getZ(),
                                    THROTTLED_ELYTRA_HORIZONTAL_SPEED,
                                    THROTTLED_ELYTRA_MAX_UPWARD_SPEED
                            );
                            if (clamped != null) {
                                player.setVelocity(clamped);
                            }
                        }
                    } finally {
                        pendingElytraCorrections.remove(playerId);
                    }
                }, () -> pendingElytraCorrections.remove(playerId));
                if (handle == null || handle.isCancelled()) {
                    pendingElytraCorrections.remove(playerId);
                }
            });
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onElytraFireworkBoost(PlayerInteractEvent event) {
        if (!elytraProtectionEnabled) {
            return;
        }
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Player player = event.getPlayer();
        if (!player.isGliding()) {
            return;
        }
        ItemStack item = event.getItem();
        if (item == null || item.getType() != Material.FIREWORK_ROCKET) {
            return;
        }
        enforceElytraProtection(player, event::setCancelled);
    }

    private static boolean isSafeToStopGliding(Player player) {
        Location loc = player.getLocation();
        int minY = player.getWorld().getMinHeight();
        Block below = loc.getBlock();
        for (int depth = 0; depth <= 3; depth++) {
            if (below.getY() < minY) {
                break;
            }
            Material type = below.getType();
            if (type.isSolid() || type == Material.WATER || type == Material.LAVA
                    || type == Material.COBWEB || type == Material.POWDER_SNOW) {
                return true;
            }
            below = below.getRelative(BlockFace.DOWN);
        }
        return false;
    }

    static Vector clampGlidingVelocity(double vx, double vy, double vz,
                                       double maxHorizontalSpeed, double maxUpwardSpeed) {
        if (!Double.isFinite(vx) || !Double.isFinite(vy) || !Double.isFinite(vz)) {
            return new Vector(0.0D, 0.0D, 0.0D);
        }
        double safeMaxHoriz = Math.max(0.0D, maxHorizontalSpeed);
        double horizSq = vx * vx + vz * vz;
        double maxHorizSq = safeMaxHoriz * safeMaxHoriz;
        boolean modified = false;

        double clampedX = vx;
        double clampedY = vy;
        double clampedZ = vz;

        if (horizSq > maxHorizSq && horizSq > 0.0D) {
            double scale = safeMaxHoriz / Math.sqrt(horizSq);
            clampedX = vx * scale;
            clampedZ = vz * scale;
            modified = true;
        }
        if (clampedY > maxUpwardSpeed) {
            clampedY = maxUpwardSpeed;
            modified = true;
        }
        return modified ? new Vector(clampedX, clampedY, clampedZ) : null;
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

    static List<String> extractCommandChainTokens(String rawInput) {
        if (rawInput == null || rawInput.isEmpty()) {
            return List.of();
        }
        String trimmed = rawInput.stripLeading().toLowerCase(Locale.ROOT);
        int start = 0;
        while (start < trimmed.length() && trimmed.charAt(start) == '/') {
            start++;
        }
        if (start >= trimmed.length()) {
            return List.of();
        }

        int firstEnd = advancePastToken(trimmed, start);
        String firstToken = trimmed.substring(start, firstEnd);
        if (firstToken.isEmpty()) {
            return List.of();
        }

        List<String> tokens = new java.util.ArrayList<>(2);
        tokens.add(firstToken);
        if (!"execute".equals(stripCommandNamespace(firstToken))) {
            return tokens;
        }

        int cursor = firstEnd;
        int depth = 0;
        while (cursor < trimmed.length() && depth < MAX_EXECUTE_UNWRAP_DEPTH) {
            cursor = skipWhitespace(trimmed, cursor);
            if (cursor >= trimmed.length()) {
                break;
            }
            int tokenEnd = advancePastToken(trimmed, cursor);
            String token = trimmed.substring(cursor, tokenEnd);
            cursor = tokenEnd;
            if (!"run".equals(token)) {
                continue;
            }
            int nextStart = skipWhitespace(trimmed, cursor);
            if (nextStart >= trimmed.length()) {
                break;
            }
            int nextEnd = advancePastToken(trimmed, nextStart);
            String nextRaw = trimmed.substring(nextStart, nextEnd);
            if ("run".equals(nextRaw) || EXECUTE_SCORE_OPERATORS.contains(nextRaw)) {
                continue;
            }
            String subCmd = extractCommandToken(nextRaw);
            if (subCmd.isEmpty()) {
                continue;
            }
            tokens.add(subCmd);
            depth++;
            cursor = nextEnd;
            if (!"execute".equals(stripCommandNamespace(subCmd))) {
                break;
            }
        }
        return tokens;
    }

    static boolean isCompletingExecuteRunCommand(String trimmedLeadingBuffer) {
        if (trimmedLeadingBuffer == null || trimmedLeadingBuffer.isEmpty()) {
            return false;
        }
        String lowered = trimmedLeadingBuffer.stripLeading().toLowerCase(Locale.ROOT);
        int start = 0;
        while (start < lowered.length() && lowered.charAt(start) == '/') {
            start++;
        }
        if (start >= lowered.length()) {
            return false;
        }
        int firstEnd = advancePastToken(lowered, start);
        if (!"execute".equals(stripCommandNamespace(lowered.substring(start, firstEnd)))) {
            return false;
        }
        boolean trailingWhitespace = Character.isWhitespace(lowered.charAt(lowered.length() - 1));
        int cursor = firstEnd;
        int depth = 0;
        while (cursor < lowered.length() && depth < MAX_EXECUTE_UNWRAP_DEPTH) {
            cursor = skipWhitespace(lowered, cursor);
            if (cursor >= lowered.length()) {
                return false;
            }
            int tokenEnd = advancePastToken(lowered, cursor);
            String token = lowered.substring(cursor, tokenEnd);
            cursor = tokenEnd;
            if (!"run".equals(token)) {
                continue;
            }
            int nextStart = skipWhitespace(lowered, cursor);
            if (nextStart >= lowered.length()) {
                return trailingWhitespace;
            }
            int nextEnd = advancePastToken(lowered, nextStart);
            String nextRaw = lowered.substring(nextStart, nextEnd);
            if ("run".equals(nextRaw) || EXECUTE_SCORE_OPERATORS.contains(nextRaw)) {
                continue;
            }
            if (nextEnd == lowered.length() && !trailingWhitespace) {
                return true;
            }
            String subCmd = extractCommandToken(nextRaw);
            if (!"execute".equals(stripCommandNamespace(subCmd))) {
                return false;
            }
            depth++;
            cursor = nextEnd;
        }
        return false;
    }

    private static int skipWhitespace(String text, int index) {
        int i = index;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int advancePastToken(String text, int start) {
        int end = start;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        return end;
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
        String lowerNamespace = (pluginNamespace == null || pluginNamespace.isBlank())
                ? null : pluginNamespace.trim().toLowerCase(Locale.ROOT);
        if (matchesCommandCandidate(cmdOnly, lowerNamespace, blocked)
                || matchesCommandCandidate(commandName, lowerNamespace, blocked)) {
            return true;
        }
        if (aliases != null) {
            for (String alias : aliases) {
                if (matchesCommandCandidate(alias, lowerNamespace, blocked)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesCommandCandidate(String raw, String lowerNamespace, Set<String> blocked) {
        String normalized = extractCommandToken(raw);
        if (normalized.isEmpty()) {
            return false;
        }
        if (blocked.contains(normalized)) {
            return true;
        }
        String stripped = stripCommandNamespace(normalized);
        if (!stripped.isEmpty()) {
            if (blocked.contains(stripped)) {
                return true;
            }
            if (lowerNamespace != null && blocked.contains(lowerNamespace + ":" + stripped)) {
                return true;
            }
        }
        return false;
    }
}

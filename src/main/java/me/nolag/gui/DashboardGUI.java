package me.nolag.gui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import me.nolag.NoLag;
import me.nolag.commands.WorldStatsCache;
import me.nolag.modules.anticheat.AntiCheatModule;
import me.nolag.modules.item.ItemExpiryModule;
import me.nolag.performance.PerformanceImpactAnalyzer.SystemSample;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import net.kyori.adventure.text.format.TextDecoration;

public final class DashboardGUI implements Listener {

    private static final Component GUI_TITLE = AdventureText.deserialize("&8NoLag Performance Dashboard");
    private static final long OPEN_COOLDOWN_NANOS = 500_000_000L;
    private static final long REFRESH_COOLDOWN_NANOS = 500_000_000L;

    private static final int SLOT_NETTY = 10;
    private static final int SLOT_PERFORMANCE = 11;
    private static final int SLOT_ANTICHEAT = 12;
    private static final int SLOT_MEMORY = 14;
    private static final int SLOT_WORLD = 15;
    private static final int SLOT_WATCHER = 16;
    private static final int SLOT_ITEM_EXPIRY = 20;
    private static final int SLOT_RAMFIXER = 22;
    private static final int SLOT_RELOAD = 24;
    private static final int SLOT_DUPE = 26;

    private static final int COOLDOWN_PRUNE_THRESHOLD = 512;

    private final NoLag plugin;
    private final WorldStatsCache worldStatsCache = new WorldStatsCache();
    private final Map<UUID, Long> lastOpenNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastRefreshNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Inventory> openViewers = new ConcurrentHashMap<>();
    private volatile ItemStack cachedFillerItem;

    public static final class DashboardHolder implements InventoryHolder {
        private volatile Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        public void setInventory(Inventory inventory) {
            this.inventory = inventory;
        }
    }

    public DashboardGUI(NoLag plugin) {
        this.plugin = plugin;
    }

    public void open(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        if (!player.hasPermission("nolag.dashboard")) {
            return;
        }
        long now = System.nanoTime();
        pruneStaleCooldowns(now);
        if (!allowOpen(lastOpenNanos, player.getUniqueId(), now)) {
            return;
        }
        DashboardHolder holder = new DashboardHolder();
        Inventory inv = Bukkit.createInventory(holder, 27, GUI_TITLE);
        holder.setInventory(inv);
        fillBackground(inv);
        populateInventory(inv);
        player.openInventory(inv);
        if (player.isOnline() && player.getOpenInventory().getTopInventory() == inv) {
            openViewers.put(player.getUniqueId(), inv);
        } else {
            openViewers.remove(player.getUniqueId(), inv);
        }
    }

    public void closeAll() {
        lastOpenNanos.clear();
        lastRefreshNanos.clear();
        if (openViewers.isEmpty()) {
            return;
        }
        Map<UUID, Inventory> snapshot = new HashMap<>(openViewers);
        openViewers.clear();

        var scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        boolean pluginActive = plugin.isEnabled();
        for (Map.Entry<UUID, Inventory> entry : snapshot.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) {
                continue;
            }
            Inventory expected = entry.getValue();
            if (folia) {
                if (pluginActive && scheduler != null) {
                    scheduler.runEntity(player, () -> closeIfDashboard(player, expected));
                }
            } else if (Bukkit.isPrimaryThread()) {
                closeIfDashboard(player, expected);
            } else if (pluginActive && scheduler != null) {
                scheduler.runEntity(player, () -> closeIfDashboard(player, expected));
            }
        }
    }

    private void closeIfDashboard(Player player, Inventory expectedInventory) {
        if (!player.isOnline()) {
            return;
        }
        Inventory topInventory = player.getOpenInventory().getTopInventory();
        if (topInventory == expectedInventory && topInventory.getHolder() instanceof DashboardHolder) {
            player.closeInventory();
        }
    }

    private void fillBackground(Inventory inv) {
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, getFillerItem());
        }
    }

    private ItemStack getFillerItem() {
        ItemStack filler = cachedFillerItem;
        if (filler == null) {
            filler = createItem(Material.BLACK_STAINED_GLASS_PANE, " ", null);
            cachedFillerItem = filler;
        }
        return filler.clone();
    }

    private void populateInventory(Inventory inv) {
        populateNetty(inv);
        populatePerformance(inv);
        populateAntiCheat(inv);
        populateMemory(inv);
        populateWorld(inv);
        populateWatcher(inv);
        populateItemExpiry(inv);
        populateRamFixer(inv);
        populateReload(inv);
        populateDupe(inv);
    }

    private void refreshSlot(Inventory inv, int slot) {
        switch (slot) {
            case SLOT_NETTY -> populateNetty(inv);
            case SLOT_PERFORMANCE -> populatePerformance(inv);
            case SLOT_ANTICHEAT -> populateAntiCheat(inv);
            case SLOT_MEMORY -> populateMemory(inv);
            case SLOT_WORLD -> populateWorld(inv);
            case SLOT_WATCHER -> populateWatcher(inv);
            case SLOT_ITEM_EXPIRY -> populateItemExpiry(inv);
            case SLOT_RAMFIXER -> populateRamFixer(inv);
            case SLOT_RELOAD -> populateReload(inv);
            case SLOT_DUPE -> populateDupe(inv);
            default -> {
            }
        }
    }

    private void populateNetty(Inventory inv) {
        var netty = plugin.getNettyProtectionModule();
        List<String> nettyLore = List.of(
                "&7Status: " + (netty != null && netty.isEnabled() ? "&aActive (Async Pipeline)" : "&cDisabled"),
                "&7Guarded Channels: &b" + (netty != null ? netty.getActiveGuardedChannelCount() : 0),
                "&7Inspected Packets: &e" + (netty != null ? netty.getTotalPacketsInspected() : 0),
                "&7Blocked Flood Packets: &c" + (netty != null ? netty.getTotalFloodPacketsBlocked() : 0),
                "&7Blocked Crash/Exploits: &c" + (netty != null ? netty.getTotalExploitsBlocked() : 0),
                "&7Throttled Bot Bursts: &c" + (netty != null ? netty.getTotalBotBurstsBlocked() : 0),
                "&7Rejected Connection Floods: &c" + (netty != null ? netty.getTotalConnectionFloodsBlocked() : 0),
                "",
                "&8Protects network off the main tick thread",
                "&e▶ Click to refresh diagnostics!"
        );
        inv.setItem(SLOT_NETTY, createItem(Material.SHIELD, "&9&lNetty Packet & Bot Guard", nettyLore));
    }

    private void populatePerformance(Inventory inv) {
        var tpsMonitor = plugin.getTPSMonitor();
        double tps = tpsMonitor != null ? tpsMonitor.getTPS() : Double.NaN;
        double mspt = tpsMonitor != null ? tpsMonitor.getMSPT() : Double.NaN;
        String tpsColor = !Double.isFinite(tps) ? "&7"
                : (tps >= 18.0 ? "&a" : (tps >= 15.0 ? "&e" : "&c"));
        String tpsText = Double.isFinite(tps) ? String.format(Locale.ROOT, "%.2f", tps) : "unavailable";
        String msptColor = !Double.isFinite(mspt) ? "&7"
                : (mspt < 40.0 ? "&a" : (mspt < 50.0 ? "&e" : "&c"));
        String msptText = Double.isFinite(mspt) && mspt >= 0.0D
                ? String.format(Locale.ROOT, "%.2f ms", mspt) : "unavailable";

        var analyzer = plugin.getPerformanceAnalyzer();
        Map<String, SystemSample> performanceSnapshot = analyzer != null ? analyzer.snapshot() : Map.of();
        List<Component> performanceLore = new ArrayList<>();
        performanceLore.add(AdventureText.deserialize("&7TPS: " + tpsColor + tpsText + " &7/ &a20.00"));
        performanceLore.add(AdventureText.deserialize("&7MSPT: " + msptColor + msptText));
        performanceLore.add(Component.empty());
        boolean hasActivity = false;
        for (var entry : performanceSnapshot.entrySet()) {
            var sample = entry.getValue();
            if (sample != null && sample.calls() > 0) {
                hasActivity = true;
                performanceLore.add(AdventureText.deserialize("&7")
                        .append(Component.text(entry.getKey()))
                        .append(AdventureText.deserialize(": &e"
                                + String.format(Locale.ROOT, "%.2f", sample.estimatedMspt())
                                + " ms/tick &8(" + String.format(Locale.ROOT, "%.0f%% of tick", sample.activityIndex())
                                + ", NoLag code only)")));
            }
        }
        if (!hasActivity) {
            performanceLore.add(AdventureText.deserialize("&7No activity recorded yet."));
        }
        inv.setItem(SLOT_PERFORMANCE, createComponentItem(Material.CLOCK,
                AdventureText.deserialize("&b&lPerformance Impact"), performanceLore));
    }

    private void populateAntiCheat(Inventory inv) {
        var ac = plugin.getAntiCheatModule();
        var boatFlyCheck = ac != null ? ac.getBoatFlyCheck() : null;
        var speedCheck = ac != null ? ac.getSpeedCheck() : null;
        var reachCheck = ac != null ? ac.getReachCheck() : null;
        List<String> acLore = List.of(
                "&7Status: " + (ac != null && ac.isEnabled() ? "&aActive" : "&cDisabled"),
                "&7Registered Checks: &eAutoTotem, BoatFly, Speed, Reach",
                "&7Tracked Players: &e" + (ac != null ? ac.getTrackedPlayerCount() : 0),
                "&7Packet Handlers: &b" + (ac != null ? ac.getPacketProtectedCount() : 0),
                "&7Total Detections: &c" + (ac != null ? ac.getDetectionCount() : 0),
                "&7AutoTotem Detections / Kicks: &e" + (ac != null ? ac.getAutoTotemDetectionCount() + " / " + ac.getAutoTotemKickCount() : "unavailable"),
                "&7BoatFly VL / Violations: &e" + (boatFlyCheck != null ? boatFlyCheck.getTotalViolationLevel() + " / " + boatFlyCheck.getDetectionCount() : "unavailable"),
                "&7Speed VL / Violations: &e" + (speedCheck != null ? speedCheck.getTotalViolationLevel() + " / " + speedCheck.getDetectionCount() : "unavailable"),
                "&7Reach VL / Violations: &e" + (reachCheck != null ? reachCheck.getTotalViolationLevel() + " / " + reachCheck.getDetectionCount() : "unavailable"),
                "&7Total Kicks: &4" + (ac != null ? ac.getKickCount() : 0),
                "&7Automatic Bans: &cNever",
                "&e▶ Click to refresh diagnostics!"
        );
        inv.setItem(SLOT_ANTICHEAT, createItem(Material.NETHERITE_SWORD,
                "&c&l" + AntiCheatModule.DISPLAY_NAME + " Engine", acLore));
    }

    private void populateMemory(Inventory inv) {
        var ramFixer = plugin.getRamFixerModule();
        var memory = ramFixer != null ? ramFixer.getSnapshot() : null;
        List<String> memLore;
        if (memory == null) {
            memLore = List.of("&cRamFixer module is unavailable.");
        } else {
            String memColor = memory.heapUsagePercent() < 70.0 ? "&a" : (memory.heapUsagePercent() < 85.0 ? "&e" : "&c");
            String processCpu = Double.isFinite(memory.processCpuPercent())
                    ? String.format(Locale.ROOT, "%.1f%%", memory.processCpuPercent()) : "sampling / unsupported";
            memLore = List.of(
                    "&7Background monitor: " + (ramFixer.isMonitorRunning() ? "&aActive" : "&cInactive"),
                    "&7Heap: " + memColor + memory.heapUsedMb() + " / " + memory.heapMaxMb() + " MB",
                    "&7Committed: &f" + memory.heapCommittedMb() + " MB",
                    "&7Non-heap: &f" + memory.nonHeapUsedMb() + " MB",
                    "&7Direct buffers: &f" + memory.directBufferUsedMb() + " MB",
                    "&7Minecraft process CPU: &e" + processCpu,
                    "&7Heap pressure: " + memColor + String.format(Locale.ROOT, "%.1f%%", memory.heapUsagePercent()),
                    "&7GC: &f" + memory.gcCollections() + " collections / " + memory.gcTimeMs() + " ms",
                    "&7Cache entries removed: &b" + ramFixer.getTotalCacheEntriesRemoved(),
                    "&7Confirmed chunk unloads: &e" + ramFixer.getTotalChunksUnloaded(),
                    "",
                    "&8Automatic maintenance runs in the background",
                    "&e▶ Click to refresh this status"
            );
        }
        inv.setItem(SLOT_MEMORY, createItem(Material.EMERALD, "&a&lMemory & JVM Usage", memLore));
    }

    private void populateWorld(Inventory inv) {
        var scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        var chunkModule = plugin.getChunkModule();
        WorldStatsCache.Snapshot worldStats = folia ? null : worldStatsCache.snapshot();
        String entitiesText = worldStats != null && worldStats.sampled()
                ? Long.toString(worldStats.entities()) : "unavailable";
        String chunksText = worldStats != null && worldStats.sampled()
                ? Long.toString(worldStats.chunks()) : "unavailable";
        int onlinePlayers = Bukkit.getOnlinePlayers().size();
        List<String> worldLore = folia
                ? List.of(
                    "&7World-wide entity/chunk totals: &8disabled",
                    "&7Online Players: &a" + onlinePlayers,
                    "&7View Distance: &b" + (chunkModule != null ? chunkModule.getCurrentViewDistance() : 0),
                    "&7Simulation Distance: &b" + (chunkModule != null ? chunkModule.getCurrentSimulationDistance() : 0),
                    "&7Chunk Pressure: &e" + (chunkModule != null ? chunkModule.getPressureLevel() : 0) + "/8",
                    "",
                    "&8Global scans are disabled in Folia mode for thread safety"
                )
                : List.of(
                    "&7Active Entities: &e" + entitiesText,
                    "&7Loaded Chunks: &e" + chunksText,
                    "&7Online Players: &a" + onlinePlayers,
                    "&7View Distance: &b" + (chunkModule != null ? chunkModule.getCurrentViewDistance() : 0),
                    "&7Simulation Distance: &b" + (chunkModule != null ? chunkModule.getCurrentSimulationDistance() : 0),
                    "&7Chunk Pressure: &e" + (chunkModule != null ? chunkModule.getPressureLevel() : 0) + "/8",
                    "&7Prefetch in flight: &e" + (chunkModule != null ? chunkModule.getPrefetchInFlight() : 0),
                    "",
                    "&8Native chunk activity is tracked with bounded overhead"
                );
        inv.setItem(SLOT_WORLD, createItem(Material.BEACON, "&6&lWorld & Entity Stats", worldLore));
    }

    private void populateWatcher(Inventory inv) {
        var tpsMonitor = plugin.getTPSMonitor();
        double tps = tpsMonitor != null ? tpsMonitor.getTPS() : Double.NaN;
        double mspt = tpsMonitor != null ? tpsMonitor.getMSPT() : Double.NaN;
        String tpsText = Double.isFinite(tps) ? String.format(Locale.ROOT, "%.2f", tps) : "unavailable";
        String msptText = Double.isFinite(mspt) && mspt >= 0.0D
                ? String.format(Locale.ROOT, "%.2f ms", mspt) : "unavailable";

        var watcher = plugin.getPluginWatcherModule();
        if (watcher != null) {
            mspt = watcher.resolveServerMspt(mspt);
            msptText = Double.isFinite(mspt) && mspt >= 0.0D
                    ? String.format(Locale.ROOT, "%.2f ms", mspt) : "unavailable";
        }
        List<Component> pluginLore = new ArrayList<>();
        pluginLore.add(AdventureText.deserialize("&7Server TPS: &b" + tpsText));
        pluginLore.add(AdventureText.deserialize("&7Server MSPT: &b" + msptText));
        pluginLore.add(AdventureText.deserialize("&7Listener analysis cycles: &e" + (watcher == null ? 0L : watcher.getAnalysisCycles())));
        pluginLore.add(Component.empty());
        if (watcher != null && watcher.getAnalysisCycles() < 4L) {
            pluginLore.add(AdventureText.deserialize("&eListener timing data is warming up"));
        }
        if (watcher == null || !watcher.isEnabled()) {
            pluginLore.add(AdventureText.deserialize("&cPlugin Lag Watcher is disabled"));
        } else {
            boolean timingsAvailable = watcher.isTimingsAvailable();
            if (!timingsAvailable) {
                pluginLore.add(AdventureText.deserialize("&cListener profiling off; listener time is n/a"));
            }
            var profiles = watcher.getTopLaggingPlugins();
            if (profiles.isEmpty()) {
                pluginLore.add(AdventureText.deserialize("&7No enabled plugins to inspect"));
            } else {
                for (int i = 0; i < Math.min(4, profiles.size()); i++) {
                    var profile = profiles.get(i);
                    String impact = timingsAvailable
                            ? "&e~" + String.format(Locale.ROOT, "%.2f", profile.msptImpact()) + " ms listener"
                            : "&8n/a";
                    String activity = timingsAvailable
                            ? "&8| &b" + String.format(Locale.ROOT, "%.1f%%", profile.activityPercent())
                            : "";
                    pluginLore.add(AdventureText.deserialize("&7")
                            .append(Component.text(profile.name()))
                            .append(AdventureText.deserialize(": " + impact + activity)));
                }
            }
        }
        pluginLore.add(Component.empty());
        pluginLore.add(AdventureText.deserialize("&8Estimated values update continuously"));
        inv.setItem(SLOT_WATCHER, createComponentItem(Material.COMPARATOR,
                AdventureText.deserialize("&d&lPlugin Lag Watcher"), pluginLore));
    }

    private void populateItemExpiry(Inventory inv) {
        var itemModule = plugin.getItemExpiryModule();
        List<String> expiryLore = List.of(
                "&7Hidden per-item expiry countdown:",
                "&7Status: " + (itemModule != null && itemModule.isEnabled() ? "&aActive" : "&cDisabled"),
                "&7Lifetime: &e" + (itemModule != null
                        ? itemModule.getConfiguredLifetimeSeconds()
                        : ItemExpiryModule.getVanillaLifetimeSeconds()) + "s",
                "&7Tracked Items: &b" + (itemModule != null ? itemModule.getTrackedItemCount() : 0),
                "",
                "&7Items despawn individually without server lag."
        );
        inv.setItem(SLOT_ITEM_EXPIRY, createItem(Material.HOPPER, "&e&lItem Expiry System", expiryLore));
    }

    private void populateRamFixer(Inventory inv) {
        List<String> ramLore = List.of(
                "&7RamFixer is maintained automatically.",
                "&7It prunes expired NoLag-owned cache data",
                "&7and inspects safe chunks under high pressure.",
                "&7It never removes gameplay entities or blocks.",
                "",
                "&e▶ Click to refresh status"
        );
        inv.setItem(SLOT_RAMFIXER, createItem(Material.EXPERIENCE_BOTTLE,
                "&b&lRamFixer Background Engine", ramLore));
    }

    private void populateReload(Inventory inv) {
        List<String> reloadLore = List.of(
                "&7Click to reload configuration files",
                "&7and restart optimization tasks.",
                "",
                "&e▶ Click to reload!"
        );
        inv.setItem(SLOT_RELOAD, createItem(Material.REDSTONE_TORCH, "&c&lReload Configuration", reloadLore));
    }

    private void populateDupe(Inventory inv) {
        var dupeProtection = plugin.getDupeProtectionModule();
        List<String> dupeLore = dupeProtection == null
                ? List.of("&cDupe protection is unavailable.")
                : List.of(
                "&7Status: " + (dupeProtection.isEnabled() ? "&aActive" : "&cDisabled"),
                "&7Blocked attempts: &c" + dupeProtection.getTotalBlockedAttempts(),
                "&7Piston-container: &e" + dupeProtection.getPistonContainerBlocks(),
                "&7Mount inventory: &e" + dupeProtection.getMountInventoryBlocks(),
                "&7Chunk overload: &e" + dupeProtection.getChunkOverloadBlocks(),
                "&7Portal-gravity: &e" + dupeProtection.getPortalGravityBlocks(),
                "&7Death/disconnect: &e" + dupeProtection.getDeathDisconnectBlocks(),
                "&7String/tripwire: &e" + dupeProtection.getStringTripwireBlocks(),
                "",
                "&e▶ Click to refresh diagnostics!"
        );
        inv.setItem(SLOT_DUPE, createItem(Material.CHEST, "&6&lDupe Protection Guard", dupeLore));
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        Inventory topInventory = event.getView().getTopInventory();
        if (!(topInventory.getHolder() instanceof DashboardHolder)) {
            return;
        }
        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        ClickType click = event.getClick();
        if (click != ClickType.LEFT && click != ClickType.RIGHT) {
            return;
        }

        int slot = event.getRawSlot();
        if (slot < 0 || slot >= topInventory.getSize()) {
            return;
        }

        if (!plugin.isEnabled() || !player.isOnline()
                || player.getOpenInventory().getTopInventory() != topInventory
                || !player.hasPermission("nolag.dashboard")) {
            return;
        }

        openViewers.putIfAbsent(player.getUniqueId(), topInventory);

        if (isRefreshSlot(slot)) {
            if (!allowRefresh(player)) {
                return;
            }
            refreshSlot(topInventory, slot);
            return;
        }

        if (slot == SLOT_ITEM_EXPIRY) {
            var itemModule = plugin.getItemExpiryModule();
            String itemPrefix = plugin.getMessageSettings().prefix();
            player.sendMessage(AdventureText.prefixed(itemPrefix,
                    "&eItem Expiry System: " + (itemModule != null && itemModule.isEnabled() ? "&aActive" : "&cDisabled")
                    + " &8| &7Timer: &e" + (itemModule != null
                    ? itemModule.getConfiguredLifetimeSeconds()
                    : ItemExpiryModule.getVanillaLifetimeSeconds()) + "s"
                    + " &8| &7Tracked: &b" + (itemModule != null ? itemModule.getTrackedItemCount() : 0) + " items"));
        } else if (slot == SLOT_RELOAD) {
            handleReloadClick(player, topInventory);
        }
    }

    private boolean isRefreshSlot(int slot) {
        return slot == SLOT_NETTY || slot == SLOT_PERFORMANCE || slot == SLOT_ANTICHEAT
                || slot == SLOT_MEMORY || slot == SLOT_WORLD || slot == SLOT_WATCHER
                || slot == SLOT_RAMFIXER || slot == SLOT_DUPE;
    }

    private boolean allowRefresh(Player player) {
        long now = System.nanoTime();
        pruneStaleCooldowns(now);
        return allowCooldown(lastRefreshNanos, player.getUniqueId(), now, REFRESH_COOLDOWN_NANOS);
    }

    private void pruneStaleCooldowns(long nowNanos) {
        if (lastOpenNanos.size() > COOLDOWN_PRUNE_THRESHOLD) {
            lastOpenNanos.entrySet().removeIf(entry ->
                    !openViewers.containsKey(entry.getKey())
                            && nowNanos - entry.getValue() >= OPEN_COOLDOWN_NANOS);
        }
        if (lastRefreshNanos.size() > COOLDOWN_PRUNE_THRESHOLD) {
            lastRefreshNanos.entrySet().removeIf(entry ->
                    !openViewers.containsKey(entry.getKey())
                            && nowNanos - entry.getValue() >= REFRESH_COOLDOWN_NANOS);
        }
    }

    static boolean allowOpen(Map<UUID, Long> timestamps, UUID playerId, long nowNanos) {
        return allowCooldown(timestamps, playerId, nowNanos, OPEN_COOLDOWN_NANOS);
    }

    static boolean allowRefresh(Map<UUID, Long> timestamps, UUID playerId, long nowNanos) {
        return allowCooldown(timestamps, playerId, nowNanos, REFRESH_COOLDOWN_NANOS);
    }

    private static boolean allowCooldown(Map<UUID, Long> timestamps, UUID playerId, long nowNanos, long cooldownNanos) {
        if (timestamps == null || playerId == null) {
            return false;
        }
        boolean[] allowed = new boolean[1];
        timestamps.compute(playerId, (id, previous) -> {
            if (previous == null || nowNanos - previous >= cooldownNanos) {
                allowed[0] = true;
                return nowNanos;
            }
            return previous;
        });
        return allowed[0];
    }

    private void handleReloadClick(Player player, Inventory expectedTopInventory) {
        var messages = plugin.getMessageSettings();
        if (!player.hasPermission("nolag.reload")) {
            player.sendMessage(AdventureText.prefixed(messages.prefix(), messages.noPermission()));
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && plugin.isEnabled()) {
            scheduler.runEntityLater(player, () -> closeIfDashboard(player, expectedTopInventory), null, 1L);
        }
        plugin.reloadPluginConfigAsync(success -> {
            if (!plugin.isEnabled() || !player.isOnline()) {
                return;
            }
            var refreshedMessages = plugin.getMessageSettings();
            String msg = success
                    ? refreshedMessages.reloadSuccess()
                    : "&cConfiguration reload failed or is already in progress. Check server logs.";
            player.sendMessage(AdventureText.prefixed(refreshedMessages.prefix(), msg));
        });
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        Inventory topInventory = event.getView().getTopInventory();
        if (!(topInventory.getHolder() instanceof DashboardHolder)) {
            return;
        }
        for (int slot : event.getRawSlots()) {
            if (slot >= 0 && slot < topInventory.getSize()) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        Inventory closedInventory = event.getInventory();
        if (closedInventory.getHolder() instanceof DashboardHolder) {
            UUID playerId = event.getPlayer().getUniqueId();
            openViewers.remove(playerId, closedInventory);
            lastRefreshNanos.remove(playerId);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        openViewers.remove(playerId);
        lastOpenNanos.remove(playerId);
        lastRefreshNanos.remove(playerId);
    }

    private static ItemStack createItem(Material material, String name, List<String> lore) {
        List<Component> loreComponents = lore == null ? null : lore.stream().map(AdventureText::deserialize).toList();
        return createComponentItem(material, AdventureText.deserialize(name), loreComponents);
    }

    private static ItemStack createComponentItem(Material material, Component name, List<Component> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(name.decoration(TextDecoration.ITALIC, false));
            if (lore != null) {
                meta.lore(lore);
            }
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            item.setItemMeta(meta);
        }
        return item;
    }
}

package me.nolag.modules.world;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import me.nolag.text.AdventureText;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

public final class WorldOptimizationModule implements Listener {

    private static final long RESCUE_COOLDOWN_NANOS = 2_000_000_000L;
    private static final long RESCUE_ENTRY_TTL_NANOS = 300_000_000_000L;
    private static final long CONFIRMATION_TTL_NANOS = 30_000_000_000L;
    private static final long PENDING_COMMAND_TIMEOUT_TICKS = 40L;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final long DUTY_CYCLE_MIN_SAMPLES = 10L;

    private final Map<UUID, Long> lastVoidRescueTime = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, OperationTicket> activeOperations = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, PendingConfirmation> pendingConfirmations = new ConcurrentHashMap<>();
    private final AtomicLong operationSequence = new AtomicLong();
    private final AtomicLong worldInitEvents = new AtomicLong();
    private final AtomicLong worldLoadEvents = new AtomicLong();
    private final AtomicLong worldUnloadEvents = new AtomicLong();
    private final AtomicLong worldSaveEvents = new AtomicLong();
    private final AtomicLong multiverseCommandsObserved = new AtomicLong();
    private final WorldOperationGuard operationGuard = new WorldOperationGuard();
    private final AtomicLong protectionSamples = new AtomicLong();
    private final AtomicLong protectionActiveSamples = new AtomicLong();
    private final AtomicBoolean dutyCycleWarningLogged = new AtomicBoolean();
    private final AtomicBoolean guardMismatchWarned = new AtomicBoolean();

    private final NoLag plugin;
    private volatile boolean voidTeleportEnabled;
    private volatile boolean enabled = true;
    private volatile boolean multiverseProtectionEnabled = true;
    private volatile boolean pauseBackgroundWork = true;
    private volatile boolean suppressTransientTpsActions = true;
    private volatile long recoveryGraceNanos = 45_000_000_000L;
    private volatile long operationTimeoutTicks = 300L;
    private volatile long saveGraceNanos = 750_000_000L;
    private volatile long lastOperationAtMillis;
    private volatile long lastWorldSaveAtMillis;
    private volatile String lastOperationSummary = "No world operation recorded.";
    private volatile String lastSavedWorldName = "Unknown";
    private volatile String messagePrefix = "&8[&6NoLag&8] &r";

    private enum OperationType {
        CREATE,
        IMPORT,
        LOAD,
        REGENERATE,
        UNLOAD,
        REMOVE,
        DELETE,
        CLONE,
        SAVE
    }

    private record PendingConfirmation(OperationType type, String worldName, long expiresAtNanos) { }

    private static final class OperationTicket {
        private final long id;
        private final OperationType type;
        private final String worldName;
        private final String sourceKey;
        private final String source;
        private final long startedAtNanos;
        private final AtomicBoolean pendingCommand;
        private final AtomicBoolean completed = new AtomicBoolean();
        private final AtomicBoolean completionScheduled = new AtomicBoolean();
        private volatile TaskHandle timeoutTask;

        private OperationTicket(long id, OperationType type, String worldName,
                                 String sourceKey, String source, boolean pendingCommand) {
            this.id = id;
            this.type = type;
            this.worldName = worldName;
            this.sourceKey = sourceKey;
            this.source = source;
            this.startedAtNanos = System.nanoTime();
            this.pendingCommand = new AtomicBoolean(pendingCommand);
        }
    }

    private record ParsedCommand(boolean multiverseCommand, boolean confirmation,
                                 OperationType type, String worldName) { }

    public WorldOptimizationModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public synchronized void reload() {
        var config = plugin.getConfig();
        enabled = config.getBoolean("features.world-optimization.enabled", true);
        multiverseProtectionEnabled = config.getBoolean(
                "features.world-optimization.multiverse-protection.enabled", true);
        pauseBackgroundWork = config.getBoolean(
                "features.world-optimization.pause-background-work", true);
        suppressTransientTpsActions = config.getBoolean(
                "features.world-optimization.suppress-transient-tps-actions", true);
        recoveryGraceNanos = clampLong(
                config.getLong("features.world-optimization.recovery-grace-seconds", 15L), 5L, 180L)
                * 1_000_000_000L;
        operationTimeoutTicks = clampLong(
                config.getLong("features.world-optimization.operation-timeout-seconds", 15L), 5L, 60L)
                * 20L;
        saveGraceNanos = clampLong(
                config.getLong("features.world-optimization.save-grace-milliseconds", 750L), 100L, 10_000L)
                * 1_000_000L;

        voidTeleportEnabled = config.getBoolean("features.void-teleport", true);
        String prefix = config.getString("messages.prefix", "&8[&6NoLag&8] &r");
        messagePrefix = prefix == null ? "&8[&6NoLag&8] &r" : prefix;

        if (!enabled) {
            stop();
            return;
        }

        if (multiverseProtectionEnabled && isMultiverseCoreAvailable()) {
            plugin.getLogger().info("[WorldOptimization] Multiverse-Core lifecycle protection is active.");
        }
    }

    public synchronized void stop() {
        for (OperationTicket ticket : activeOperations.values()) {
            if (ticket.timeoutTask != null && !ticket.timeoutTask.isCancelled()) {
                ticket.timeoutTask.cancel();
            }
            ticket.completed.set(true);
        }
        activeOperations.clear();
        pendingConfirmations.clear();
        lastVoidRescueTime.clear();
        operationGuard.reset();
        protectionSamples.set(0L);
        protectionActiveSamples.set(0L);
        dutyCycleWarningLogged.set(false);
        guardMismatchWarned.set(false);
        // A stopped module must never rescue players: the configured switch alone is not enough.
        voidTeleportEnabled = false;
    }

    public int trimCaches() {
        final long now = System.nanoTime();
        java.util.concurrent.atomic.AtomicInteger removed = new java.util.concurrent.atomic.AtomicInteger();
        removed.addAndGet(abandonStaleOperations(now));
        recordProtectionDutyCycle();
        lastVoidRescueTime.forEach((id, timestamp) -> {
            if (now - timestamp > RESCUE_ENTRY_TTL_NANOS
                    && lastVoidRescueTime.remove(id, timestamp)) {
                removed.incrementAndGet();
            }
        });
        pendingConfirmations.forEach((key, pending) -> {
            if (now >= pending.expiresAtNanos() && pendingConfirmations.remove(key, pending)) {
                removed.incrementAndGet();
            }
        });
        return removed.get();
    }

    /**
     * Closes operations older than twice the configured timeout. A ticket whose timeout task could
     * not be scheduled, and whose world never fires a lifecycle event, would otherwise keep the
     * guard busy for the rest of the uptime.
     */
    private int abandonStaleOperations(long nowNanos) {
        long hardCapNanos = Math.max(1L, operationTimeoutTicks * 2L) * 50_000_000L;
        int abandoned = operationGuard.abandonOlderThan(nowNanos, hardCapNanos);
        if (abandoned <= 0) {
            return 0;
        }

        int closed = 0;
        for (OperationTicket ticket : activeOperations.values()) {
            if (nowNanos - ticket.startedAtNanos < hardCapNanos) {
                continue;
            }
            if (!ticket.completed.compareAndSet(false, true)) {
                continue;
            }
            ticket.pendingCommand.set(false);
            activeOperations.remove(ticket.id, ticket);
            synchronized (ticket) {
                TaskHandle timeout = ticket.timeoutTask;
                ticket.timeoutTask = null;
                if (timeout != null && !timeout.isCancelled()) {
                    timeout.cancel();
                }
            }
            closed++;
        }

        plugin.getLogger().warning("[WorldOptimization] Forced " + closed
                + " stale world operation(s) to close after " + (hardCapNanos / 1_000_000_000L)
                + "s without a lifecycle event; recovery protection is released.");
        return closed;
    }

    /**
     * Samples whether operation protection is active. A protection window that covers more than
     * half of the samples means the adaptive features are effectively switched off, which is a
     * configuration problem rather than a transient operation.
     */
    private void recordProtectionDutyCycle() {
        if (!enabled) {
            return;
        }
        long samples = protectionSamples.incrementAndGet();
        if (isWorldOperationProtectionActive()) {
            protectionActiveSamples.incrementAndGet();
        }
        if (samples < DUTY_CYCLE_MIN_SAMPLES || dutyCycleWarningLogged.get()) {
            return;
        }
        long activeSamples = protectionActiveSamples.get();
        if (activeSamples * 2L <= samples) {
            return;
        }
        if (!dutyCycleWarningLogged.compareAndSet(false, true)) {
            return;
        }
        plugin.getLogger().warning("[WorldOptimization] Recovery protection was active in "
                + (activeSamples * 100L / samples) + "% of recent samples; adaptive features are "
                + "switched off most of the time. Lower "
                + "features.world-optimization.recovery-grace-seconds when worlds load or unload "
                + "frequently.");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isMultiverseCoreAvailable() {
        Plugin multiverse = Bukkit.getPluginManager().getPlugin("Multiverse-Core");
        return multiverse != null && multiverse.isEnabled();
    }

    public boolean isWorldOperationRunning() {
        long hardCapNanos = Math.max(1L, operationTimeoutTicks * 2L) * 50_000_000L;
        return operationGuard.isOperationRunning(System.nanoTime(), hardCapNanos);
    }

    public boolean isWorldOperationProtectionActive() {
        return enabled && operationGuard.isProtected(System.nanoTime());
    }

    public boolean shouldPauseBackgroundWork() {
        return enabled && pauseBackgroundWork && operationGuard.isProtected(System.nanoTime());
    }

    public boolean shouldSuppressTransientTpsActions() {
        return enabled && suppressTransientTpsActions
                && operationGuard.isProtected(System.nanoTime());
    }

    public int getActiveOperationCount() {
        int tracked = activeOperations.size();
        int guarded = operationGuard.getActiveOperationCount();
        if (tracked != guarded && guardMismatchWarned.compareAndSet(false, true)) {
            plugin.getLogger().warning("[WorldOptimization] Operation bookkeeping mismatch: "
                    + tracked + " open ticket(s) but the guard counts " + guarded
                    + ". Stale guard entries are released by the periodic sweep.");
        }
        return tracked;
    }

    public long getWorldSaveEventCount() {
        return worldSaveEvents.get();
    }

    public String getStatusSummary() {
        long now = System.nanoTime();
        long remainingNanos = operationGuard.getRemainingProtectionNanos(now);
        long remainingSeconds = (remainingNanos + 999_999_999L) / 1_000_000_000L;
        long nowMillis = System.currentTimeMillis();
        String protectionState = operationGuard.isOperationRunning()
                ? "operation-active"
                : (isWorldOperationProtectionActive() ? remainingSeconds + "s" : "inactive");
        return "Multiverse-Core=" + (isMultiverseCoreAvailable() ? "detected" : "not detected")
                + ", activeOperations=" + activeOperations.size()
                + ", guardedOperations=" + operationGuard.getActiveOperationCount()
                + ", recoveryProtection=" + protectionState
                + ", commandsObserved=" + multiverseCommandsObserved.get()
                + ", worldEvents=" + worldInitEvents.get() + "/" + worldLoadEvents.get() + "/" + worldUnloadEvents.get()
                + ", savesObserved=" + worldSaveEvents.get()
                + ", lastSavedWorld=" + lastSavedWorldName
                + ", lastSaveAge=" + (lastWorldSaveAtMillis == 0L ? "never" : Math.max(0L, (nowMillis - lastWorldSaveAtMillis) / 1_000L) + "s")
                + ", lastOperationAge=" + (lastOperationAtMillis == 0L ? "never" : Math.max(0L, (nowMillis - lastOperationAtMillis) / 1_000L) + "s")
                + ", lastOperation=" + lastOperationSummary;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        if (!enabled || !multiverseProtectionEnabled || !isMultiverseCoreAvailable()) {
            return;
        }
        observeMultiverseCommand(event.getMessage(), event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        if (!enabled || !multiverseProtectionEnabled || !isMultiverseCoreAvailable()) {
            return;
        }
        observeMultiverseCommand(event.getCommand(), event.getSender());
    }

    private void observeMultiverseCommand(String commandLine, CommandSender sender) {
        ParsedCommand parsed = parseMultiverseCommand(commandLine);
        if (!parsed.multiverseCommand()) {
            return;
        }

        long now = System.nanoTime();
        if (!pendingConfirmations.isEmpty()) {
            pendingConfirmations.forEach((key, pending) -> {
                if (now >= pending.expiresAtNanos()) {
                    pendingConfirmations.remove(key, pending);
                }
            });
        }

        String sourceKey = getSourceKey(sender);
        if (parsed.confirmation()) {
            PendingConfirmation pending = pendingConfirmations.remove(sourceKey);
            if (pending == null || pending.expiresAtNanos() - now < 0L) {
                return;
            }
            multiverseCommandsObserved.incrementAndGet();
            if (!hasSourceOperation(sourceKey, pending.type(), pending.worldName())) {
                beginOperation(pending.type(), pending.worldName(), sourceKey, "Multiverse-Core confirmation", true);
            }
            return;
        }

        if (parsed.type() == null || parsed.worldName() == null || parsed.worldName().isBlank()) {
            pendingConfirmations.remove(sourceKey);
            return;
        }

        multiverseCommandsObserved.incrementAndGet();
        if (parsed.type() == OperationType.DELETE) {
            long expiresAt = System.nanoTime() + CONFIRMATION_TTL_NANOS;
            pendingConfirmations.put(sourceKey,
                    new PendingConfirmation(parsed.type(), parsed.worldName(), expiresAt));
            return;
        }

        pendingConfirmations.remove(sourceKey);
        beginOperation(parsed.type(), parsed.worldName(), sourceKey, "Multiverse-Core command", true);
    }

    private ParsedCommand parseMultiverseCommand(String commandLine) {
        if (commandLine == null || commandLine.isBlank()) {
            return new ParsedCommand(false, false, null, "");
        }

        String normalized = commandLine.trim();
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        String[] tokens = WHITESPACE.split(normalized);
        if (tokens.length == 0) {
            return new ParsedCommand(false, false, null, "");
        }

        String root = stripNamespace(tokens[0]).toLowerCase(Locale.ROOT);
        if (root.equals("mvconfirm")) {
            return new ParsedCommand(true, true, null, "");
        }

        String subcommand;
        int worldArgumentIndex;
        if (root.equals("mv") || root.equals("multiverse")) {
            if (tokens.length < 2) {
                return new ParsedCommand(true, false, null, "");
            }
            subcommand = tokens[1].toLowerCase(Locale.ROOT);
            worldArgumentIndex = 2;
        } else {
            subcommand = switch (root) {
                case "mvcreate" -> "create";
                case "mvimport" -> "import";
                case "mvload" -> "load";
                case "mvregen" -> "regen";
                case "mvunload" -> "unload";
                case "mvremove" -> "remove";
                case "mvdelete" -> "delete";
                case "mvclone" -> "clone";
                case "mvsave" -> "save";
                default -> null;
            };
            if (subcommand == null) {
                return new ParsedCommand(false, false, null, "");
            }
            worldArgumentIndex = 1;
        }

        if (subcommand.equals("confirm")) {
            return new ParsedCommand(true, true, null, "");
        }

        OperationType type = switch (subcommand) {
            case "create" -> OperationType.CREATE;
            case "import" -> OperationType.IMPORT;
            case "load" -> OperationType.LOAD;
            case "regen" -> OperationType.REGENERATE;
            case "unload" -> OperationType.UNLOAD;
            case "remove" -> OperationType.REMOVE;
            case "delete" -> OperationType.DELETE;
            case "clone" -> OperationType.CLONE;
            case "save" -> OperationType.SAVE;
            default -> null;
        };

        String worldName = worldArgumentIndex < tokens.length ? tokens[worldArgumentIndex] : "";
        if (worldName.startsWith("--")) {
            worldName = "";
        }
        return new ParsedCommand(true, false, type, worldName);
    }

    private String stripNamespace(String value) {
        int separator = value.lastIndexOf(':');
        return separator >= 0 ? value.substring(separator + 1) : value;
    }

    private String getSourceKey(CommandSender sender) {
        if (sender instanceof Player player) {
            return player.getUniqueId().toString();
        }
        return sender == null ? "unknown" : sender.getName().toLowerCase(Locale.ROOT);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldInit(WorldInitEvent event) {
        if (!enabled) {
            return;
        }
        worldInitEvents.incrementAndGet();
        World world = event.getWorld();
        OperationTicket existing = findMatchingOperation(world.getName(), OperationType.CREATE, OperationType.IMPORT,
                OperationType.LOAD, OperationType.REGENERATE, OperationType.CLONE);
        if (existing != null) {
            confirmPendingOperation(existing, "Bukkit world initialization");
        } else {
            beginOperation(OperationType.CREATE, world.getName(), "world-event", "Bukkit world initialization", false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        if (!enabled) {
            return;
        }
        worldLoadEvents.incrementAndGet();
        World world = event.getWorld();
        boolean completed = completeMatchingOperation(world.getName(), OperationType.CREATE,
                OperationType.IMPORT, OperationType.LOAD, OperationType.REGENERATE, OperationType.CLONE);
        if (!completed) {
            OperationTicket ticket = beginOperation(OperationType.LOAD, world.getName(),
                    "world-event", "Bukkit world load", false);
            completeOperation(ticket, "World load event");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (!enabled) {
            return;
        }
        worldUnloadEvents.incrementAndGet();
        World world = event.getWorld();
        boolean completed = completeMatchingOperation(world.getName(), OperationType.UNLOAD);
        if (!completed) {
            OperationTicket lifecycleFollowUp = findMatchingOperation(world.getName(),
                    OperationType.REGENERATE, OperationType.REMOVE, OperationType.DELETE);
            if (lifecycleFollowUp != null) {
                confirmPendingOperation(lifecycleFollowUp, "Bukkit world unload");
            } else {
                OperationTicket ticket = beginOperation(OperationType.UNLOAD, world.getName(),
                        "world-event", "Bukkit world unload", false);
                completeOperation(ticket, "World unload event");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldSave(WorldSaveEvent event) {
        if (!enabled) {
            return;
        }
        World world = event.getWorld();
        worldSaveEvents.incrementAndGet();
        lastWorldSaveAtMillis = System.currentTimeMillis();
        lastSavedWorldName = world == null ? "Unknown" : world.getName();
        OperationTicket saveTicket = world == null ? null : findMatchingOperation(world.getName(), OperationType.SAVE);
        if (saveTicket != null) {
            confirmPendingOperation(saveTicket, "Bukkit world save");
            if (saveTicket.completionScheduled.compareAndSet(false, true)) {
                plugin.getSchedulerAdapter().runGlobalLater(
                        () -> completeOperation(saveTicket, "World save cycle completed"), 1L);
            }
        } else {
            operationGuard.protectFor(System.nanoTime(), saveGraceNanos);
        }
    }

    private OperationTicket beginOperation(OperationType type, String worldName,
                                           String sourceKey, String source, boolean pendingCommand) {
        long id = operationSequence.incrementAndGet();
        OperationTicket ticket = new OperationTicket(id, type, worldName == null ? "" : worldName,
                sourceKey == null ? "unknown" : sourceKey, source, pendingCommand);
        activeOperations.put(id, ticket);
        operationGuard.beginOperation(ticket.startedAtNanos);

        if (pendingCommand) {
            // A confirmed DELETE can spend seconds in file I/O; the short pending window would
            // drop its protection while the deletion is still running.
            long pendingTimeout = ticket.type == OperationType.DELETE
                    ? operationTimeoutTicks
                    : Math.min(operationTimeoutTicks, PENDING_COMMAND_TIMEOUT_TICKS);
            synchronized (ticket) {
                TaskHandle timeout = plugin.getSchedulerAdapter().runGlobalLater(
                        () -> cancelPendingOperation(ticket, "No world lifecycle event observed"),
                        pendingTimeout);
                ticket.timeoutTask = timeout;
                if (timeout == null || timeout.isCancelled()) {
                    activeOperations.remove(ticket.id, ticket);
                    ticket.completed.set(true);
                    operationGuard.cancelOperation(ticket.startedAtNanos);
                }
            }
            return ticket;
        }

        recordConfirmedOperationStart(ticket);
        scheduleFullTimeout(ticket);
        plugin.getLogger().fine("[WorldOptimization] Started " + lastOperationSummary + ".");
        return ticket;
    }

    private void recordConfirmedOperationStart(OperationTicket ticket) {
        lastOperationAtMillis = System.currentTimeMillis();
        lastOperationSummary = ticket.type.name() + " " + (ticket.worldName.isBlank() ? "worlds" : ticket.worldName)
                + " via " + ticket.source;
    }

    private void scheduleFullTimeout(OperationTicket ticket) {
        synchronized (ticket) {
            if (ticket.completed.get()) {
                return;
            }
            TaskHandle previous = ticket.timeoutTask;
            if (previous != null && !previous.isCancelled()) {
                previous.cancel();
            }
            TaskHandle timeout = plugin.getSchedulerAdapter().runGlobalLater(
                    () -> completeOperation(ticket, "Operation timeout"), operationTimeoutTicks);
            ticket.timeoutTask = timeout;
            if (timeout == null || timeout.isCancelled()) {
                plugin.getLogger().warning("[WorldOptimization] Could not schedule a world-operation "
                        + "timeout; closing the operation now instead of waiting for a lifecycle event.");
                // Fail-safe: without a timeout task an unobserved world keeps the guard busy and
                // switches off every adaptive feature that reads the protection window.
                completeOperation(ticket, "Timeout scheduling failed");
            }
        }
    }

    private void confirmPendingOperation(OperationTicket ticket, String reason) {
        if (ticket == null || ticket.completed.get() || !ticket.pendingCommand.compareAndSet(true, false)) {
            return;
        }
        recordConfirmedOperationStart(ticket);
        scheduleFullTimeout(ticket);
        plugin.getLogger().fine("[WorldOptimization] Confirmed " + lastOperationSummary + " (" + reason + ").");
    }

    private OperationTicket findMatchingOperation(String worldName, OperationType... acceptedTypes) {
        for (OperationTicket ticket : activeOperations.values()) {
            if (matchesWorldName(ticket.worldName, worldName) && containsType(ticket.type, acceptedTypes)) {
                return ticket;
            }
        }
        return null;
    }

    private boolean completeMatchingOperation(String worldName, OperationType... acceptedTypes) {
        boolean completed = false;
        for (OperationTicket ticket : activeOperations.values()) {
            if (!matchesWorldName(ticket.worldName, worldName) || !containsType(ticket.type, acceptedTypes)) {
                continue;
            }
            completeOperation(ticket, "World lifecycle event");
            completed = true;
        }
        return completed;
    }

    private boolean hasSourceOperation(String sourceKey, OperationType type, String worldName) {
        for (OperationTicket ticket : activeOperations.values()) {
            if (ticket.sourceKey.equals(sourceKey) && ticket.type == type
                    && matchesWorldName(ticket.worldName, worldName)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesWorldName(String expected, String actual) {
        if (expected == null || expected.isBlank() || actual == null || actual.isBlank()) {
            return false;
        }
        String left = expected.toLowerCase(Locale.ROOT);
        String right = actual.toLowerCase(Locale.ROOT);
        return left.equals(right) || stripNamespace(left).equals(stripNamespace(right));
    }

    private boolean containsType(OperationType actual, OperationType[] acceptedTypes) {
        for (OperationType accepted : acceptedTypes) {
            if (actual == accepted) {
                return true;
            }
        }
        return false;
    }

    private void cancelPendingOperation(OperationTicket ticket, String reason) {
        if (ticket == null || !ticket.pendingCommand.get() || !ticket.completed.compareAndSet(false, true)) {
            return;
        }
        activeOperations.remove(ticket.id, ticket);
        synchronized (ticket) {
            TaskHandle timeout = ticket.timeoutTask;
            ticket.timeoutTask = null;
            if (timeout != null && !timeout.isCancelled()) {
                timeout.cancel();
            }
        }
        operationGuard.cancelOperation(ticket.startedAtNanos);
        plugin.getLogger().fine("[WorldOptimization] Cancelled unconfirmed command operation "
                + ticket.type.name() + " " + (ticket.worldName.isBlank() ? "worlds" : ticket.worldName)
                + " (" + reason + ").");
    }

    private void completeOperation(OperationTicket ticket, String reason) {
        if (ticket == null || !ticket.completed.compareAndSet(false, true)) {
            return;
        }
        ticket.pendingCommand.set(false);
        activeOperations.remove(ticket.id, ticket);
        synchronized (ticket) {
            TaskHandle timeout = ticket.timeoutTask;
            ticket.timeoutTask = null;
            if (timeout != null && !timeout.isCancelled()) {
                timeout.cancel();
            }
        }
        long recoveryNanos = switch (ticket.type) {
            case SAVE -> saveGraceNanos;
            case LOAD -> Math.min(recoveryGraceNanos, 5_000_000_000L);
            default -> recoveryGraceNanos;
        };
        operationGuard.finishOperation(ticket.startedAtNanos, System.nanoTime(), recoveryNanos);
        removeMatchingPendingConfirmation(ticket);
        long durationMillis = Math.max(0L, (System.nanoTime() - ticket.startedAtNanos) / 1_000_000L);
        lastOperationAtMillis = System.currentTimeMillis();
        lastOperationSummary = ticket.type.name() + " "
                + (ticket.worldName.isBlank() ? "worlds" : ticket.worldName)
                + " completed in " + durationMillis + "ms";
        plugin.getLogger().fine("[WorldOptimization] " + lastOperationSummary + " (" + reason + ").");
    }

    /**
     * Removes only the pending confirmation that belongs to this ticket. Removing by source key
     * alone also deleted an unrelated DELETE confirmation from the same sender.
     */
    private void removeMatchingPendingConfirmation(OperationTicket ticket) {
        pendingConfirmations.forEach((key, pending) -> {
            if (key.equals(ticket.sourceKey)
                    && pending.type() == ticket.type
                    && matchesWorldName(ticket.worldName, pending.worldName())) {
                pendingConfirmations.remove(key, pending);
            }
        });
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        lastVoidRescueTime.remove(playerId);
        pendingConfirmations.remove(playerId.toString());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!enabled || !voidTeleportEnabled) {
            return;
        }
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            return;
        }

        final Location to = event.getTo();
        if (to == null || to.getWorld() == null) {
            return;
        }

        final Location from = event.getFrom();
        if (from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ()) {
            return;
        }

        final Player player = event.getPlayer();
        final GameMode gameMode = player.getGameMode();
        if (gameMode == GameMode.CREATIVE || gameMode == GameMode.SPECTATOR
                || player.hasPermission("nolag.unsafe.bypass")) {
            return;
        }

        final World sourceWorld = to.getWorld();
        if (to.getY() >= sourceWorld.getMinHeight() - 2.0) {
            return;
        }

        final long now = System.nanoTime();
        final UUID playerId = player.getUniqueId();
        final Long lastRescue = lastVoidRescueTime.get(playerId);
        if (lastRescue != null && now - lastRescue < RESCUE_COOLDOWN_NANOS) {
            return;
        }
        lastVoidRescueTime.put(playerId, now);

        scheduler.runEntity(player, () -> {
            if (!enabled || !voidTeleportEnabled) {
                lastVoidRescueTime.remove(playerId, now);
                return;
            }
            if (!player.isOnline() || !player.isValid() || player.isDead()) {
                lastVoidRescueTime.remove(playerId, now);
                return;
            }

            if (player.getWorld() != sourceWorld
                    || player.getLocation().getY() >= sourceWorld.getMinHeight() - 2.0) {
                lastVoidRescueTime.remove(playerId, now);
                return;
            }

            Location destination = player.getRespawnLocation();
            if (destination == null || destination.getWorld() == null) {
                destination = sourceWorld.getSpawnLocation();
            }
            destination = destination.clone();

            player.setFallDistance(0.0F);
            player.setVelocity(new Vector(0.0, 0.0, 0.0));
            player.teleportAsync(destination).whenComplete((success, throwable) -> {
                if (throwable != null || !Boolean.TRUE.equals(success)) {
                    lastVoidRescueTime.remove(playerId, now);
                    return;
                }
                scheduler.runEntity(player, () -> {
                    if (!enabled || !voidTeleportEnabled || !player.isOnline() || player.isDead()) {
                        lastVoidRescueTime.remove(playerId, now);
                        return;
                    }
                    player.setFallDistance(0.0F);
                    player.setVelocity(new Vector(0.0, 0.0, 0.0));
                    player.sendMessage(AdventureText.prefixed(messagePrefix, "&aYou have been safely rescued from the void!"));
                }, () -> lastVoidRescueTime.remove(playerId, now));
            });
        }, () -> lastVoidRescueTime.remove(playerId, now));
    }
}

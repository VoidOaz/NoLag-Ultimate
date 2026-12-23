package me.nolag.modules.world;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import me.nolag.text.AdventureText;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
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
    private static final long DUTY_CYCLE_SAMPLE_INTERVAL_NANOS = 10_000_000_000L;
    private static final long GUARD_MISMATCH_WARN_INTERVAL_NANOS = 60_000_000_000L;
    private static final long PERIODIC_SAVE_GRACE_COOLDOWN_NANOS = 15_000_000_000L;

    private static final int MAX_PENDING_CONFIRMATIONS_PER_SOURCE = 8;

    private final Map<UUID, Long> lastVoidRescueTime = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, OperationTicket> activeOperations = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<PendingConfirmation>> pendingConfirmations = new ConcurrentHashMap<>();
    private final AtomicLong operationSequence = new AtomicLong();
    private final AtomicLong lastGuardTimestampNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong worldInitEvents = new AtomicLong();
    private final AtomicLong worldLoadEvents = new AtomicLong();
    private final AtomicLong worldUnloadEvents = new AtomicLong();
    private final AtomicLong worldSaveEvents = new AtomicLong();
    private final AtomicLong multiverseCommandsObserved = new AtomicLong();
    private final WorldOperationGuard operationGuard = new WorldOperationGuard();
    private final AtomicLong protectionSamples = new AtomicLong();
    private final AtomicLong protectionActiveSamples = new AtomicLong();
    private final AtomicLong lastDutyCycleSampleNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastGuardMismatchWarnNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastPeriodicSaveGraceNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean dutyCycleWarningLogged = new AtomicBoolean();

    private final NoLag plugin;
    private volatile boolean folia;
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

    enum OperationType {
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

    record PendingConfirmation(OperationType type, String worldName, long expiresAtNanos) { }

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
                                String sourceKey, String source, boolean pendingCommand,
                                long startedAtNanos) {
            this.id = id;
            this.type = type;
            this.worldName = worldName;
            this.sourceKey = sourceKey;
            this.source = source;
            this.startedAtNanos = startedAtNanos;
            this.pendingCommand = new AtomicBoolean(pendingCommand);
        }
    }

    record ParsedCommand(boolean multiverseCommand, boolean confirmation,
                         OperationType type, String worldName) { }

    public WorldOptimizationModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public synchronized void reload() {
        var config = plugin.getConfig();
        folia = PlatformDetector.isFolia(plugin.getSchedulerAdapter());
        enabled = config.getBoolean("features.world-optimization.enabled", true);
        multiverseProtectionEnabled = config.getBoolean(
                "features.world-optimization.multiverse-protection.enabled", true);
        String root = "features.world-optimization.";
        pauseBackgroundWork = config.getBoolean(root + "pause-background-work", true);
        suppressTransientTpsActions = config.getBoolean(root + "suppress-transient-tps-actions", true);
        recoveryGraceNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(1L, Math.min(300L, config.getLong(root + "recovery-grace-seconds", 15L))));
        operationTimeoutTicks = Math.max(20L, Math.min(1200L, config.getLong(root + "operation-timeout-ticks", 300L)));
        saveGraceNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, Math.min(10000L, config.getLong(root + "save-grace-ms", 750L))));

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
        lastDutyCycleSampleNanos.set(Long.MIN_VALUE);
        lastGuardMismatchWarnNanos.set(Long.MIN_VALUE);
        lastPeriodicSaveGraceNanos.set(Long.MIN_VALUE);
        dutyCycleWarningLogged.set(false);
        voidTeleportEnabled = false;
    }

    public int trimCaches() {
        long now = System.nanoTime();
        int removed = abandonStaleOperations(now);
        recordProtectionDutyCycle(now);
        for (var entry : lastVoidRescueTime.entrySet()) {
            if (now - entry.getValue() > RESCUE_ENTRY_TTL_NANOS
                    && lastVoidRescueTime.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        for (var entry : pendingConfirmations.entrySet()) {
            Deque<PendingConfirmation> queue = entry.getValue();
            synchronized (queue) {
                int before = queue.size();
                queue.removeIf(pending -> now >= pending.expiresAtNanos());
                removed += Math.max(0, before - queue.size());
                if (queue.isEmpty()) {
                    pendingConfirmations.remove(entry.getKey(), queue);
                }
            }
        }
        return removed;
    }

    private long hardCapNanos() {
        return Math.max(1L, operationTimeoutTicks * 2L) * 50_000_000L;
    }

    private int abandonStaleOperations(long nowNanos) {
        long hardCapNanos = hardCapNanos();
        int abandoned = operationGuard.abandonOlderThan(nowNanos, hardCapNanos, recoveryGraceNanos);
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

        if (closed > 0) {
            plugin.getLogger().warning("[WorldOptimization] Forced " + closed
                    + " stale world operation(s) to close after " + (hardCapNanos / 1_000_000_000L)
                    + "s without a lifecycle event; recovery protection window started.");
        }
        return closed;
    }

    private void recordProtectionDutyCycle(long now) {
        if (!enabled) {
            return;
        }
        long previous = lastDutyCycleSampleNanos.get();
        if (previous != Long.MIN_VALUE && now - previous < DUTY_CYCLE_SAMPLE_INTERVAL_NANOS) {
            return;
        }
        if (!lastDutyCycleSampleNanos.compareAndSet(previous, now)) {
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
        return operationGuard.isOperationRunning(System.nanoTime(), hardCapNanos());
    }

    public boolean isWorldOperationProtectionActive() {
        return enabled && operationGuard.isProtected(System.nanoTime(), hardCapNanos());
    }

    public boolean shouldPauseBackgroundWork() {
        return enabled && pauseBackgroundWork && operationGuard.isProtected(System.nanoTime(), hardCapNanos());
    }

    public boolean shouldSuppressTransientTpsActions() {
        return enabled && suppressTransientTpsActions
                && operationGuard.isProtected(System.nanoTime(), hardCapNanos());
    }

    public int getActiveOperationCount() {
        int tracked = activeOperations.size();
        int guarded = operationGuard.getActiveOperationCount();
        if (tracked != guarded) {
            long now = System.nanoTime();
            long lastWarn = lastGuardMismatchWarnNanos.get();
            if ((lastWarn == Long.MIN_VALUE || now - lastWarn >= GUARD_MISMATCH_WARN_INTERVAL_NANOS)
                    && lastGuardMismatchWarnNanos.compareAndSet(lastWarn, now)) {
                plugin.getLogger().warning("[WorldOptimization] Operation bookkeeping mismatch: "
                        + tracked + " open ticket(s) but the guard counts " + guarded
                        + ". Stale guard entries are released by the periodic sweep.");
            }
        }
        return Math.max(tracked, guarded);
    }

    public long getWorldSaveEventCount() {
        return worldSaveEvents.get();
    }

    public String getStatusSummary() {
        long now = System.nanoTime();
        long hardCap = hardCapNanos();
        long remainingNanos = operationGuard.getRemainingProtectionNanos(now);
        long remainingSeconds = (remainingNanos + 999_999_999L) / 1_000_000_000L;
        long nowMillis = System.currentTimeMillis();
        String protectionState = operationGuard.isOperationRunning(now, hardCap)
                ? "operation-active"
                : (operationGuard.isProtected(now, hardCap) ? remainingSeconds + "s" : "inactive");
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
        String sourceKey = getSourceKey(sender);
        if (parsed.confirmation()) {
            PendingConfirmation pending = pollValidConfirmation(sourceKey, now);
            if (pending == null) {
                return;
            }
            multiverseCommandsObserved.incrementAndGet();
            if (!hasSourceOperation(sourceKey, pending.type(), pending.worldName())) {
                beginOperation(pending.type(), pending.worldName(), sourceKey, "Multiverse-Core confirmation", true);
            }
            return;
        }

        if (parsed.type() == null || parsed.worldName() == null || parsed.worldName().isBlank()) {
            return;
        }

        multiverseCommandsObserved.incrementAndGet();
        if (parsed.type() == OperationType.DELETE) {
            long expiresAt = now + CONFIRMATION_TTL_NANOS;
            enqueuePendingConfirmation(sourceKey,
                    new PendingConfirmation(parsed.type(), parsed.worldName(), expiresAt), now);
            return;
        }

        beginOperation(parsed.type(), parsed.worldName(), sourceKey, "Multiverse-Core command", true);
    }

    private void enqueuePendingConfirmation(String sourceKey, PendingConfirmation confirmation, long now) {
        Deque<PendingConfirmation> queue = pendingConfirmations.computeIfAbsent(sourceKey, ignored -> new ArrayDeque<>());
        synchronized (queue) {
            enqueuePendingConfirmationLocked(queue, confirmation, now, MAX_PENDING_CONFIRMATIONS_PER_SOURCE);
        }
    }

    static void enqueuePendingConfirmationLocked(Deque<PendingConfirmation> queue,
                                                 PendingConfirmation confirmation,
                                                 long now,
                                                 int maxPerSource) {
        queue.removeIf(pending -> now >= pending.expiresAtNanos());
        while (queue.size() >= Math.max(1, maxPerSource)) {
            queue.pollFirst();
        }
        queue.addLast(confirmation);
    }

    private PendingConfirmation pollValidConfirmation(String sourceKey, long now) {
        Deque<PendingConfirmation> queue = pendingConfirmations.get(sourceKey);
        if (queue == null) {
            return null;
        }
        PendingConfirmation matched;
        boolean empty;
        synchronized (queue) {
            matched = pollValidConfirmationLocked(queue, now);
            empty = queue.isEmpty();
        }
        if (empty) {
            pendingConfirmations.remove(sourceKey, queue);
        }
        return matched;
    }

    static PendingConfirmation pollValidConfirmationLocked(Deque<PendingConfirmation> queue, long now) {
        PendingConfirmation next;
        while ((next = queue.pollFirst()) != null) {
            if (now < next.expiresAtNanos()) {
                return next;
            }
        }
        return null;
    }

    static ParsedCommand parseMultiverseCommand(String commandLine) {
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

        String root = stripNamespaceStatic(tokens[0]).toLowerCase(Locale.ROOT);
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

        String worldName = type == null ? "" : resolveWorldArgument(tokens, worldArgumentIndex);
        return new ParsedCommand(true, false, type, worldName);
    }

    static String resolveWorldArgument(String[] tokens, int startIndex) {
        if (tokens == null || startIndex < 0 || startIndex >= tokens.length) {
            return "";
        }
        for (int i = startIndex; i < tokens.length; i++) {
            String token = tokens[i];
            String lower = token.toLowerCase(Locale.ROOT);
            if (lower.startsWith("--world=")) {
                return token.substring("--world=".length());
            }
            if ((lower.equals("--world") || lower.equals("-w")) && i + 1 < tokens.length) {
                String candidate = tokens[i + 1];
                if (!candidate.startsWith("-")) {
                    return candidate;
                }
            }
        }
        for (int i = startIndex; i < tokens.length; i++) {
            String token = tokens[i];
            if (!token.startsWith("-") && !token.isBlank()) {
                return token;
            }
        }
        return "";
    }

    private static String stripNamespaceStatic(String value) {
        int separator = value.lastIndexOf(':');
        return separator >= 0 ? value.substring(separator + 1) : value;
    }

    private String getSourceKey(CommandSender sender) {
        if (sender instanceof Player player) {
            return player.getUniqueId().toString();
        }
        return sender.getName().toLowerCase(Locale.ROOT);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldInit(WorldInitEvent event) {
        if (!enabled || !multiverseProtectionEnabled) {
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
        if (!enabled || !multiverseProtectionEnabled) {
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
        if (!enabled || !multiverseProtectionEnabled) {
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
        lastSavedWorldName = world.getName();
        OperationTicket saveTicket = multiverseProtectionEnabled
                ? findMatchingOperation(world.getName(), OperationType.SAVE)
                : null;
        if (saveTicket != null) {
            confirmPendingOperation(saveTicket, "Bukkit world save");
            if (saveTicket.completionScheduled.compareAndSet(false, true)) {
                SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
                TaskHandle handle = scheduler == null ? null : scheduler.runGlobalLater(
                        () -> completeOperation(saveTicket, "World save cycle completed"), 1L);
                if (handle == null || handle.isCancelled()) {
                    completeOperation(saveTicket, "World save completion fallback");
                }
            }
        } else if (saveGraceNanos > 0L && tryClaimPeriodicSaveGrace(System.nanoTime())) {
            operationGuard.protectFor(System.nanoTime(), saveGraceNanos);
        }
    }

    boolean tryClaimPeriodicSaveGrace(long nowNanos) {
        long cooldown = Math.max(PERIODIC_SAVE_GRACE_COOLDOWN_NANOS, saveGraceNanos * 4L);
        long prev = lastPeriodicSaveGraceNanos.get();
        if (prev != Long.MIN_VALUE && nowNanos - prev < cooldown) {
            return false;
        }
        return lastPeriodicSaveGraceNanos.compareAndSet(prev, nowNanos);
    }

    private long nextGuardTimestampNanos() {
        return lastGuardTimestampNanos.updateAndGet(prev -> {
            long now = System.nanoTime();
            return prev == Long.MIN_VALUE || now > prev ? now : prev + 1L;
        });
    }

    private OperationTicket beginOperation(OperationType type, String worldName,
                                           String sourceKey, String source, boolean pendingCommand) {
        long id = operationSequence.incrementAndGet();
        long startedAt = nextGuardTimestampNanos();
        OperationTicket ticket = new OperationTicket(id, type, worldName, sourceKey, source, pendingCommand, startedAt);
        activeOperations.put(id, ticket);
        operationGuard.beginOperation(ticket.startedAtNanos);

        if (pendingCommand) {
            long pendingTimeout = ticket.type == OperationType.DELETE
                    ? operationTimeoutTicks
                    : Math.min(operationTimeoutTicks, PENDING_COMMAND_TIMEOUT_TICKS);
            synchronized (ticket) {
                SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
                TaskHandle timeout = scheduler == null ? null : scheduler.runGlobalLater(
                        () -> cancelPendingOperation(ticket, "No world lifecycle event observed"),
                        pendingTimeout);
                ticket.timeoutTask = timeout;
                if (timeout == null || timeout.isCancelled()) {
                    activeOperations.remove(ticket.id, ticket);
                    ticket.completed.set(true);
                    operationGuard.cancelOperation(ticket.startedAtNanos);
                    lastOperationAtMillis = System.currentTimeMillis();
                    lastOperationSummary = ticket.type.name() + " "
                            + (ticket.worldName.isBlank() ? "worlds" : ticket.worldName)
                            + " aborted (scheduler unavailable)";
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
                completeOperation(ticket, "Timeout scheduling failed");
            }
        }
    }

    private void confirmPendingOperation(OperationTicket ticket, String reason) {
        if (ticket.completed.get() || !ticket.pendingCommand.compareAndSet(true, false)) {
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
        if (expected.isBlank() || actual.isBlank()) {
            return false;
        }
        String left = expected.toLowerCase(Locale.ROOT);
        String right = actual.toLowerCase(Locale.ROOT);
        return left.equals(right) || stripNamespaceStatic(left).equals(stripNamespaceStatic(right));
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
        if (!ticket.pendingCommand.get() || !ticket.completed.compareAndSet(false, true)) {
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
        if (!ticket.completed.compareAndSet(false, true)) {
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

    private void removeMatchingPendingConfirmation(OperationTicket ticket) {
        Deque<PendingConfirmation> queue = pendingConfirmations.get(ticket.sourceKey);
        if (queue == null) {
            return;
        }
        boolean empty;
        synchronized (queue) {
            queue.removeIf(pending -> pending.type() == ticket.type
                    && matchesWorldName(ticket.worldName, pending.worldName()));
            empty = queue.isEmpty();
        }
        if (empty) {
            pendingConfirmations.remove(ticket.sourceKey, queue);
        }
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

        TaskHandle handle = scheduler.runEntity(player, () -> {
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

            resolveAndTeleportSafeRescue(scheduler, player, playerId, sourceWorld, now);
        }, () -> lastVoidRescueTime.remove(playerId, now));
        if (handle == null || handle.isCancelled()) {
            lastVoidRescueTime.remove(playerId, now);
        }
    }

    private void resolveAndTeleportSafeRescue(SchedulerAdapter scheduler,
                                              Player player,
                                              UUID playerId,
                                              World sourceWorld,
                                              long rescueTimestamp) {
        Location respawnCandidate = player.getRespawnLocation();
        Location spawnCandidate = sourceWorld.getSpawnLocation();

        if (isValidCandidateCoords(respawnCandidate)) {
            if (isCandidateLocallyVerifiable(respawnCandidate, folia)) {
                Location safeRespawn = sanitizeRescueCandidate(respawnCandidate);
                if (safeRespawn != null) {
                    performPlayerVoidTeleport(scheduler, player, playerId, rescueTimestamp, safeRespawn);
                    return;
                }
            } else {
                resolveCandidateInTargetRegionAsync(scheduler, respawnCandidate, false, safeRespawn -> {
                    if (safeRespawn != null) {
                        dispatchPlayerVoidTeleport(scheduler, player, playerId, sourceWorld, rescueTimestamp, safeRespawn);
                    } else {
                        resolveSpawnAndTeleportAsync(scheduler, player, playerId, sourceWorld, spawnCandidate, rescueTimestamp);
                    }
                });
                return;
            }
        }

        resolveSpawnAndTeleportAsync(scheduler, player, playerId, sourceWorld, spawnCandidate, rescueTimestamp);
    }

    private void resolveSpawnAndTeleportAsync(SchedulerAdapter scheduler,
                                              Player player,
                                              UUID playerId,
                                              World sourceWorld,
                                              Location spawnCandidate,
                                              long rescueTimestamp) {
        if (isValidCandidateCoords(spawnCandidate) && isCandidateLocallyVerifiable(spawnCandidate, folia)) {
            Location safeSpawn = findBestLocalSpawnLocation(spawnCandidate);
            Location destination = safeSpawn != null ? safeSpawn : clampSpawnFallback(spawnCandidate, sourceWorld);
            if (destination == null) {
                lastVoidRescueTime.remove(playerId, rescueTimestamp);
                return;
            }
            dispatchPlayerVoidTeleport(scheduler, player, playerId, sourceWorld, rescueTimestamp, destination);
            return;
        }

        resolveCandidateInTargetRegionAsync(scheduler, spawnCandidate, true, safeSpawn -> {
            Location destination = safeSpawn != null ? safeSpawn : clampSpawnFallback(spawnCandidate, sourceWorld);
            if (destination == null) {
                lastVoidRescueTime.remove(playerId, rescueTimestamp);
                return;
            }
            dispatchPlayerVoidTeleport(scheduler, player, playerId, sourceWorld, rescueTimestamp, destination);
        });
    }

    private void resolveCandidateInTargetRegionAsync(SchedulerAdapter scheduler,
                                                      Location candidate,
                                                      boolean allowSurfaceFallback,
                                                      Consumer<Location> callback) {
        if (!isValidCandidateCoords(candidate)) {
            callback.accept(null);
            return;
        }
        if (isCandidateLocallyVerifiable(candidate, folia)) {
            Location resolved = allowSurfaceFallback
                    ? findBestLocalSpawnLocation(candidate)
                    : sanitizeRescueCandidate(candidate);
            callback.accept(resolved);
            return;
        }
        World candidateWorld = candidate.getWorld();
        int chunkX = candidate.getBlockX() >> 4;
        int chunkZ = candidate.getBlockZ() >> 4;
        Location regionLoc = candidate.clone();
        try {
            candidateWorld.getChunkAtAsync(chunkX, chunkZ, false).whenComplete((chunk, error) -> {
                if (error != null || chunk == null || !enabled || !voidTeleportEnabled) {
                    callback.accept(null);
                    return;
                }
                TaskHandle regionHandle = scheduler.runRegion(regionLoc, () -> {
                    if (!enabled || !voidTeleportEnabled || !candidateWorld.isChunkLoaded(chunkX, chunkZ)) {
                        callback.accept(null);
                        return;
                    }
                    Location verified = allowSurfaceFallback
                            ? findBestLocalSpawnLocation(regionLoc)
                            : sanitizeRescueCandidate(regionLoc);
                    callback.accept(verified);
                });
                if (regionHandle == null || regionHandle.isCancelled()) {
                    callback.accept(null);
                }
            });
        } catch (RuntimeException | LinkageError ex) {
            callback.accept(null);
        }
    }

    private void dispatchPlayerVoidTeleport(SchedulerAdapter scheduler,
                                            Player player,
                                            UUID playerId,
                                            World sourceWorld,
                                            long rescueTimestamp,
                                            Location destination) {
        if (destination == null) {
            lastVoidRescueTime.remove(playerId, rescueTimestamp);
            return;
        }
        TaskHandle entityHandle = scheduler.runEntity(player, () -> {
            if (!enabled || !voidTeleportEnabled || !player.isOnline() || !player.isValid() || player.isDead()) {
                lastVoidRescueTime.remove(playerId, rescueTimestamp);
                return;
            }
            if (player.getWorld() != sourceWorld
                    || player.getLocation().getY() >= sourceWorld.getMinHeight() - 2.0) {
                lastVoidRescueTime.remove(playerId, rescueTimestamp);
                return;
            }
            performPlayerVoidTeleport(scheduler, player, playerId, rescueTimestamp, destination);
        }, () -> lastVoidRescueTime.remove(playerId, rescueTimestamp));
        if (entityHandle == null || entityHandle.isCancelled()) {
            lastVoidRescueTime.remove(playerId, rescueTimestamp);
        }
    }

    private void performPlayerVoidTeleport(SchedulerAdapter scheduler,
                                           Player player,
                                           UUID playerId,
                                           long rescueTimestamp,
                                           Location destination) {
        player.setFallDistance(0.0F);
        player.setVelocity(new Vector(0.0, 0.0, 0.0));
        player.teleportAsync(destination).whenComplete((success, throwable) -> {
            if (throwable != null || !Boolean.TRUE.equals(success)) {
                lastVoidRescueTime.remove(playerId, rescueTimestamp);
                return;
            }
            scheduler.runEntity(player, () -> {
                if (!enabled || !voidTeleportEnabled || !player.isOnline() || player.isDead()) {
                    lastVoidRescueTime.remove(playerId, rescueTimestamp);
                    return;
                }
                player.setFallDistance(0.0F);
                player.setVelocity(new Vector(0.0, 0.0, 0.0));
                player.sendMessage(AdventureText.prefixed(messagePrefix, "&aYou have been safely rescued from the void!"));
            }, () -> lastVoidRescueTime.remove(playerId, rescueTimestamp));
        });
    }

    private Location findBestLocalSpawnLocation(Location spawn) {
        Location direct = sanitizeRescueCandidate(spawn);
        if (direct != null) {
            return direct;
        }
        if (!isValidCandidateCoords(spawn) || !isCandidateLocallyVerifiable(spawn, folia)) {
            return null;
        }
        World world = spawn.getWorld();
        int blockX = spawn.getBlockX();
        int blockZ = spawn.getBlockZ();
        int maxAllowedY = world.getMaxHeight() - 2;
        int surfaceY = world.getHighestBlockYAt(blockX, blockZ) + 1;
        for (int dy = 0; dy <= 2; dy++) {
            int y = surfaceY + dy;
            if (y - 1 >= world.getMinHeight() && y < maxAllowedY && isSafeStandColumn(world, blockX, y, blockZ)) {
                Location adjusted = spawn.clone();
                adjusted.setY(y);
                return adjusted;
            }
        }
        return null;
    }

    private static Location clampSpawnFallback(Location spawn, World sourceWorld) {
        Location base = spawn != null && spawn.getWorld() != null ? spawn : sourceWorld.getSpawnLocation();
        if (base == null || base.getWorld() == null) {
            return null;
        }
        Location fallback = base.clone();
        double minSafeY = fallback.getWorld().getMinHeight() + 1.0;
        if (fallback.getY() < minSafeY) {
            fallback.setY(minSafeY);
        }
        return fallback;
    }

    static boolean isValidCandidateCoords(Location candidate) {
        if (candidate == null || candidate.getWorld() == null) {
            return false;
        }
        return Double.isFinite(candidate.getY())
                && candidate.getY() >= candidate.getWorld().getMinHeight() + 1.0;
    }

    static boolean canVerifyCandidateSynchronously(boolean isFolia, boolean ownedByRegion, boolean chunkLoaded) {
        return (!isFolia || ownedByRegion) && chunkLoaded;
    }

    private static boolean isCandidateLocallyVerifiable(Location candidate, boolean isFolia) {
        if (candidate == null || candidate.getWorld() == null) {
            return false;
        }
        boolean owned = !isFolia || Bukkit.isOwnedByCurrentRegion(candidate);
        if (!owned) {
            return false;
        }
        int blockX = candidate.getBlockX();
        int blockZ = candidate.getBlockZ();
        return candidate.getWorld().isChunkLoaded(blockX >> 4, blockZ >> 4);
    }

    Location sanitizeRescueCandidate(Location candidate) {
        if (!isValidCandidateCoords(candidate) || !isCandidateLocallyVerifiable(candidate, folia)) {
            return null;
        }
        World world = candidate.getWorld();
        int blockX = candidate.getBlockX();
        int blockY = candidate.getBlockY();
        int blockZ = candidate.getBlockZ();
        int maxAllowedY = world.getMaxHeight() - 2;
        for (int dy = 0; dy <= 3; dy++) {
            int y = blockY + dy;
            if (y - 1 < world.getMinHeight() || y >= maxAllowedY) {
                continue;
            }
            if (isSafeStandColumn(world, blockX, y, blockZ)) {
                Location adjusted = candidate.clone();
                adjusted.setY(y);
                return adjusted;
            }
        }
        return null;
    }

    private static boolean isSafeStandColumn(World world, int x, int feetY, int z) {
        Block floor = world.getBlockAt(x, feetY - 1, z);
        Block feet = world.getBlockAt(x, feetY, z);
        Block head = world.getBlockAt(x, feetY + 1, z);
        return isSafeStandMaterials(floor.getType(), feet.getType(), head.getType());
    }

    static boolean isSafeStandMaterials(Material floor, Material feet, Material head) {
        if (floor == null || feet == null || head == null) {
            return false;
        }
        if (!floor.isSolid() || isHazardousBlock(floor)) {
            return false;
        }
        return !feet.isSolid() && !isHazardousBlock(feet)
                && !head.isSolid() && !isHazardousBlock(head);
    }

    private static boolean isHazardousBlock(Material material) {
        return material == Material.LAVA
                || material == Material.FIRE
                || material == Material.SOUL_FIRE
                || material == Material.CAMPFIRE
                || material == Material.SOUL_CAMPFIRE
                || material == Material.MAGMA_BLOCK
                || material == Material.CACTUS
                || material == Material.SWEET_BERRY_BUSH
                || material == Material.POWDER_SNOW;
    }
}

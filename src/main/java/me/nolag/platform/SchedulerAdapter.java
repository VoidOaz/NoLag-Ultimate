package me.nolag.platform;

import me.nolag.NoLag;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class SchedulerAdapter {

    private static final String FOLIA_GLOBAL_SCHEDULER =
            "io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler";
    private static final String FOLIA_REGION_SCHEDULER =
            "io.papermc.paper.threadedregions.scheduler.RegionScheduler";
    private static final String FOLIA_ASYNC_SCHEDULER =
            "io.papermc.paper.threadedregions.scheduler.AsyncScheduler";
    private static final String FOLIA_ENTITY_SCHEDULER =
            "io.papermc.paper.threadedregions.scheduler.EntityScheduler";
    private static final String FOLIA_SCHEDULED_TASK =
            "io.papermc.paper.threadedregions.scheduler.ScheduledTask";

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();

    private final NoLag plugin;
    private final boolean foliaDetected;
    private final boolean foliaEnabled;
    private final Set<TaskHandle> activeTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    private final Object globalRegionScheduler;
    private final Object regionScheduler;
    private final Object asyncScheduler;

    private final MethodHandle globalRun;
    private final MethodHandle globalRunDelayed;
    private final MethodHandle globalRunAtFixedRate;

    private final MethodHandle regionRun;
    private final MethodHandle regionRunDelayed;
    private final MethodHandle regionRunAtFixedRate;

    private final MethodHandle asyncRunNow;
    private final MethodHandle asyncRunDelayed;
    private final MethodHandle asyncRunAtFixedRate;

    private final MethodHandle entityGetScheduler;
    private final MethodHandle entityRun;
    private final MethodHandle entityRunDelayed;
    private final MethodHandle entityRunAtFixedRate;

    private final MethodHandle scheduledCancel;
    private final MethodHandle scheduledIsCancelled;
    private final MethodHandle globalTickThreadCheck;

    private volatile boolean foliaBindingWarningLogged;

    public SchedulerAdapter(NoLag plugin) {
        if (plugin == null) {
            throw new IllegalArgumentException("plugin cannot be null");
        }

        this.plugin = plugin;
        this.foliaDetected = PlatformDetector.detect() == PlatformDetector.Platform.FOLIA;

        if (!foliaDetected) {
            globalRegionScheduler = null;
            regionScheduler = null;
            asyncScheduler = null;

            globalRun = null;
            globalRunDelayed = null;
            globalRunAtFixedRate = null;
            regionRun = null;
            regionRunDelayed = null;
            regionRunAtFixedRate = null;
            asyncRunNow = null;
            asyncRunDelayed = null;
            asyncRunAtFixedRate = null;
            entityGetScheduler = null;
            entityRun = null;
            entityRunDelayed = null;
            entityRunAtFixedRate = null;
            scheduledCancel = null;
            scheduledIsCancelled = null;
            globalTickThreadCheck = null;
            foliaEnabled = false;
            return;
        }

        FoliaBindings bindings = createFoliaBindings();
        globalRegionScheduler = bindings.globalScheduler;
        regionScheduler = bindings.regionScheduler;
        asyncScheduler = bindings.asyncScheduler;
        globalRun = bindings.globalRun;
        globalRunDelayed = bindings.globalRunDelayed;
        globalRunAtFixedRate = bindings.globalRunAtFixedRate;
        regionRun = bindings.regionRun;
        regionRunDelayed = bindings.regionRunDelayed;
        regionRunAtFixedRate = bindings.regionRunAtFixedRate;
        asyncRunNow = bindings.asyncRunNow;
        asyncRunDelayed = bindings.asyncRunDelayed;
        asyncRunAtFixedRate = bindings.asyncRunAtFixedRate;
        entityGetScheduler = bindings.entityGetScheduler;
        entityRun = bindings.entityRun;
        entityRunDelayed = bindings.entityRunDelayed;
        entityRunAtFixedRate = bindings.entityRunAtFixedRate;
        scheduledCancel = bindings.scheduledCancel;
        scheduledIsCancelled = bindings.scheduledIsCancelled;
        globalTickThreadCheck = bindings.globalTickThreadCheck;
        foliaEnabled = bindings.valid;
    }

    private FoliaBindings createFoliaBindings() {
        try {
            Object global = invokeStatic(Bukkit.class, "getGlobalRegionScheduler");
            Object region = invokeStatic(Bukkit.class, "getRegionScheduler");
            Object async = invokeStatic(Bukkit.class, "getAsyncScheduler");

            if (global == null || region == null || async == null) {
                logFoliaBindingFailure("one or more scheduler instances are null");
                return FoliaBindings.invalid();
            }

            Class<?> globalType = Class.forName(FOLIA_GLOBAL_SCHEDULER);
            Class<?> regionType = Class.forName(FOLIA_REGION_SCHEDULER);
            Class<?> asyncType = Class.forName(FOLIA_ASYNC_SCHEDULER);
            Class<?> entityType = Class.forName(FOLIA_ENTITY_SCHEDULER);
            Class<?> scheduledTaskType = Class.forName(FOLIA_SCHEDULED_TASK);

            MethodHandle globalRun = bind(globalType, global, "run",
                    MethodType.methodType(Object.class, Plugin.class, Consumer.class),
                    Plugin.class, Consumer.class);
            MethodHandle globalRunDelayed = bind(globalType, global, "runDelayed",
                    MethodType.methodType(Object.class, Plugin.class, Consumer.class, long.class),
                    Plugin.class, Consumer.class, long.class);
            MethodHandle globalRunAtFixedRate = bind(globalType, global, "runAtFixedRate",
                    MethodType.methodType(Object.class, Plugin.class, Consumer.class, long.class, long.class),
                    Plugin.class, Consumer.class, long.class, long.class);

            MethodHandle regionRun = bind(regionType, region,
                    "run",
                    MethodType.methodType(Object.class, Plugin.class, Location.class, Consumer.class),
                    Plugin.class, Location.class, Consumer.class);
            MethodHandle regionRunDelayed = bind(regionType, region,
                    "runDelayed",
                    MethodType.methodType(Object.class, Plugin.class, Location.class, Consumer.class, long.class),
                    Plugin.class, Location.class, Consumer.class, long.class);
            MethodHandle regionRunAtFixedRate = null;
            try {
                regionRunAtFixedRate = bind(regionType, region,
                        "runAtFixedRate",
                        MethodType.methodType(Object.class, Plugin.class, Location.class, Consumer.class, long.class, long.class),
                        Plugin.class, Location.class, Consumer.class, long.class, long.class);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}

            MethodHandle asyncRunNow = bind(asyncType, async, "runNow",
                    MethodType.methodType(Object.class, Plugin.class, Consumer.class),
                    Plugin.class, Consumer.class);
            MethodHandle asyncRunDelayed = null;
            MethodHandle asyncRunAtFixedRate = null;
            try {
                asyncRunDelayed = bind(asyncType, async, "runDelayed",
                        MethodType.methodType(Object.class, Plugin.class, Consumer.class, long.class, TimeUnit.class),
                        Plugin.class, Consumer.class, long.class, TimeUnit.class);
                asyncRunAtFixedRate = bind(asyncType, async, "runAtFixedRate",
                        MethodType.methodType(Object.class, Plugin.class, Consumer.class, long.class, long.class, TimeUnit.class),
                        Plugin.class, Consumer.class, long.class, long.class, TimeUnit.class);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}

            MethodHandle entityGetScheduler = adapt(
                    unreflect(Entity.class.getMethod("getScheduler")),
                    MethodType.methodType(Object.class, Entity.class));

            MethodHandle entityRun = adapt(
                    unreflect(entityType.getMethod("run", Plugin.class, Consumer.class, Runnable.class)),
                    MethodType.methodType(Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class));
            MethodHandle entityRunDelayed = adapt(
                    unreflect(entityType.getMethod("runDelayed", Plugin.class, Consumer.class, Runnable.class, long.class)),
                    MethodType.methodType(Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class, long.class));
            MethodHandle entityRunAtFixedRate = null;
            try {
                entityRunAtFixedRate = adapt(
                        unreflect(entityType.getMethod("runAtFixedRate", Plugin.class, Consumer.class, Runnable.class, long.class, long.class)),
                        MethodType.methodType(Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class, long.class, long.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}

            MethodHandle scheduledCancel = adapt(
                    unreflect(scheduledTaskType.getMethod("cancel")),
                    MethodType.methodType(void.class, Object.class));
            MethodHandle scheduledIsCancelled = adapt(
                    unreflect(scheduledTaskType.getMethod("isCancelled")),
                    MethodType.methodType(boolean.class, Object.class));
            MethodHandle globalTickThreadCheck = null;
            try {
                globalTickThreadCheck = adapt(
                        unreflect(Bukkit.class.getMethod("isGlobalTickThread")),
                        MethodType.methodType(boolean.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}

            return new FoliaBindings(
                    true,
                    global,
                    region,
                    async,
                    globalRun,
                    globalRunDelayed,
                    globalRunAtFixedRate,
                    regionRun,
                    regionRunDelayed,
                    regionRunAtFixedRate,
                    asyncRunNow,
                    asyncRunDelayed,
                    asyncRunAtFixedRate,
                    entityGetScheduler,
                    entityRun,
                    entityRunDelayed,
                    entityRunAtFixedRate,
                    scheduledCancel,
                    scheduledIsCancelled,
                    globalTickThreadCheck
            );
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logFoliaBindingFailure(e.getClass().getSimpleName() + ": " + safeMessage(e));
            return FoliaBindings.invalid();
        }
    }

    private static Object invokeStatic(Class<?> owner, String methodName) throws ReflectiveOperationException {
        Method method = owner.getMethod(methodName);
        return method.invoke(null);
    }

    private static MethodHandle bind(Class<?> owner, Object target, String name,
                                     MethodType adaptedType, Class<?>... parameterTypes)
            throws ReflectiveOperationException {
        Method method = owner.getMethod(name, parameterTypes);
        return adapt(unreflect(method).bindTo(target), adaptedType);
    }

    private static MethodHandle unreflect(Method method) throws IllegalAccessException {
        return LOOKUP.unreflect(method);
    }

    private static MethodHandle adapt(MethodHandle handle, MethodType targetType) {
        return handle.asType(targetType);
    }

    private void logFoliaBindingFailure(String reason) {
        if (foliaBindingWarningLogged) return;
        foliaBindingWarningLogged = true;
        plugin.getLogger().severe("Folia scheduler binding failed (" + reason + "). "
                + "No unsafe Bukkit fallback will be used; Folia-bound operations fail closed.");
    }

    private static String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank() ? "unknown error" : message;
    }

    public boolean isFolia() {
        return foliaDetected;
    }

    public boolean isFoliaSchedulerReady() {
        return foliaDetected && foliaEnabled;
    }

    public boolean isGlobalThread() {
        if (!foliaDetected) {
            return Bukkit.isPrimaryThread();
        }
        if (globalTickThreadCheck == null) {
            return false;
        }
        try {
            return (boolean) globalTickThreadCheck.invokeExact();
        } catch (Throwable error) {
            if (error instanceof Error err) {
                throw err;
            }
            return false;
        }
    }

    public TaskHandle runGlobal(Runnable runnable) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTask(plugin, (Runnable) task));
        } else {
            if (!foliaEnabled || globalRun == null) return TaskHandle.EMPTY;

            Object scheduled = invokeGlobalRun(task);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runGlobalLater(Runnable runnable, long delayTicks) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long safeDelay = Math.max(1L, delayTicks);

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskLater(plugin, (Runnable) task, safeDelay));
        } else {
            if (!foliaEnabled || globalRunDelayed == null) return TaskHandle.EMPTY;

            Object scheduled = invokeGlobalRunDelayed(task, safeDelay);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runGlobalTimer(Runnable runnable, long initialDelayTicks, long periodTicks) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long initial = Math.max(1L, initialDelayTicks);
        long period = Math.max(1L, periodTicks);

        TimerTask timerTask = new TimerTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskTimer(plugin, (Runnable) timerTask, initial, period));
        } else {
            if (!foliaEnabled || globalRunAtFixedRate == null) return TaskHandle.EMPTY;
            Object scheduled = invokeGlobalRunAtFixedRate(timerTask, initial, period);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        timerTask.handleRef.set(handle);
        track(handle);
        return handle;
    }

    public TaskHandle runRegion(Location location, Runnable runnable) {
        if (runnable == null || isShutdownOrDisabled() || location == null || location.getWorld() == null) {
            return TaskHandle.EMPTY;
        }

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTask(plugin, (Runnable) task));
        } else {
            if (!foliaEnabled || regionRun == null) return TaskHandle.EMPTY;

            Object scheduled = invokeRegionRun(location, task);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runRegionLater(Location location, Runnable runnable, long delayTicks) {
        if (runnable == null || isShutdownOrDisabled() || location == null || location.getWorld() == null) {
            return TaskHandle.EMPTY;
        }
        long safeDelay = Math.max(1L, delayTicks);

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskLater(plugin, (Runnable) task, safeDelay));
        } else {
            if (!foliaEnabled || regionRunDelayed == null) return TaskHandle.EMPTY;

            Object scheduled = invokeRegionRunDelayed(location, task, safeDelay);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runRegionTimer(Location location, Runnable runnable, long initialDelayTicks, long periodTicks) {
        if (runnable == null || isShutdownOrDisabled() || location == null || location.getWorld() == null) {
            return TaskHandle.EMPTY;
        }
        long initial = Math.max(1L, initialDelayTicks);
        long period = Math.max(1L, periodTicks);

        TimerTask timerTask = new TimerTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskTimer(plugin, (Runnable) timerTask, initial, period));
        } else {
            if (!foliaEnabled || regionRunAtFixedRate == null) return TaskHandle.EMPTY;

            Object scheduled = invokeRegionRunAtFixedRate(location, timerTask, initial, period);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        timerTask.handleRef.set(handle);
        track(handle);
        return handle;
    }

    public TaskHandle runEntity(Entity entity, Runnable runnable) {
        return runEntity(entity, runnable, null);
    }

    public TaskHandle runEntity(Entity entity, Runnable runnable, Runnable retiredCallback) {
        if (runnable == null || entity == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;

        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicReference<TaskHandle> handleRef = new AtomicReference<>();
        final Runnable cleanup = () -> {
            completed.set(true);
            TaskHandle tracked = handleRef.get();
            if (tracked != null) {
                activeTasks.remove(tracked);
            }
        };

        final TaskHandle handle;
        if (!foliaDetected) {
            Runnable trackedRunnable = () -> {
                try {
                    if (isShutdownOrDisabled()) {
                        return;
                    }
                    if (entity.isValid()) {
                        runnable.run();
                    } else if (retiredCallback != null) {
                        retiredCallback.run();
                    }
                } finally {
                    cleanup.run();
                }
            };
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTask(plugin, trackedRunnable));
        } else {
            if (!foliaEnabled || entityGetScheduler == null || entityRun == null) return TaskHandle.EMPTY;

            Object scheduler = invokeEntityGetScheduler(entity);
            if (scheduler == null) return TaskHandle.EMPTY;

            Runnable guardedRunnable = () -> {
                if (!isShutdownOrDisabled()) {
                    runnable.run();
                }
            };
            Runnable trackedRunnable = asConsumerRunnable(guardedRunnable, cleanup);
            Consumer<Object> trackedCallback = asConsumer(trackedRunnable);
            Runnable trackedRetired = () -> {
                try {
                    if (retiredCallback != null && !isShutdownOrDisabled()) {
                        retiredCallback.run();
                    }
                } finally {
                    cleanup.run();
                }
            };
            Object scheduled = invokeEntityRun(scheduler, trackedCallback, trackedRetired);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, handleRef, completed);
        return handle;
    }

    public boolean runEntityForShutdown(Entity entity, Runnable runnable) {
        if (runnable == null || entity == null) {
            return false;
        }
        if (!foliaDetected) {
            if (Bukkit.isPrimaryThread()) {
                if (entity.isValid()) {
                    runnable.run();
                }
                return true;
            }
            if (!plugin.isEnabled()) {
                return false;
            }
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (entity.isValid()) {
                        runnable.run();
                    }
                });
                return true;
            } catch (RuntimeException | LinkageError ignored) {
                return false;
            }
        }
        if (!foliaEnabled || !plugin.isEnabled() || entityGetScheduler == null || entityRun == null) {
            return false;
        }
        Object scheduler = invokeEntityGetScheduler(entity);
        if (scheduler == null) {
            return false;
        }
        Runnable guarded = () -> {
            if (entity.isValid()) {
                runnable.run();
            }
        };
        return invokeEntityRun(scheduler, asConsumer(guarded), null) != null;
    }

    public TaskHandle runEntityLater(Entity entity, Runnable runnable, long delayTicks) {
        return runEntityLater(entity, runnable, null, delayTicks);
    }

    public TaskHandle runEntityLater(Entity entity, Runnable runnable, Runnable retiredCallback, long delayTicks) {
        if (runnable == null || entity == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long safeDelay = Math.max(1L, delayTicks);

        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicReference<TaskHandle> handleRef = new AtomicReference<>();
        final Runnable cleanup = () -> {
            completed.set(true);
            TaskHandle tracked = handleRef.get();
            if (tracked != null) {
                activeTasks.remove(tracked);
            }
        };

        final TaskHandle handle;
        if (!foliaDetected) {
            Runnable trackedRunnable = () -> {
                try {
                    if (isShutdownOrDisabled()) {
                        return;
                    }
                    if (entity.isValid()) {
                        runnable.run();
                    } else if (retiredCallback != null) {
                        retiredCallback.run();
                    }
                } finally {
                    cleanup.run();
                }
            };
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskLater(plugin, trackedRunnable, safeDelay));
        } else {
            if (!foliaEnabled || entityGetScheduler == null || entityRunDelayed == null) return TaskHandle.EMPTY;

            Object scheduler = invokeEntityGetScheduler(entity);
            if (scheduler == null) return TaskHandle.EMPTY;

            Runnable guardedRunnable = () -> {
                if (!isShutdownOrDisabled()) {
                    runnable.run();
                }
            };
            Runnable trackedRunnable = asConsumerRunnable(guardedRunnable, cleanup);
            Consumer<Object> trackedCallback = asConsumer(trackedRunnable);
            Runnable trackedRetired = () -> {
                try {
                    if (retiredCallback != null && !isShutdownOrDisabled()) {
                        retiredCallback.run();
                    }
                } finally {
                    cleanup.run();
                }
            };
            Object scheduled = invokeEntityRunDelayed(scheduler, trackedCallback, trackedRetired, safeDelay);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, handleRef, completed);
        return handle;
    }

    public TaskHandle runEntityTimer(Entity entity, Runnable runnable, long initialDelayTicks, long periodTicks) {
        return runEntityTimer(entity, runnable, null, initialDelayTicks, periodTicks);
    }

    public TaskHandle runEntityTimer(Entity entity, Runnable runnable, Runnable retiredCallback,
                                     long initialDelayTicks, long periodTicks) {
        if (runnable == null || entity == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long initial = Math.max(1L, initialDelayTicks);
        long period = Math.max(1L, periodTicks);

        final AtomicReference<TaskHandle> handleRef = new AtomicReference<>();
        final TaskHandle handle;
        if (!foliaDetected) {
            Runnable guarded = () -> {
                if (isShutdownOrDisabled()) {
                    cancelAndUntrack(handleRef.get());
                    return;
                }
                if (entity.isValid()) {
                    runnable.run();
                } else {
                    cancelAndUntrack(handleRef.get());
                    if (retiredCallback != null) {
                        retiredCallback.run();
                    }
                }
            };
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskTimer(plugin, guarded, initial, period));
        } else {
            if (!foliaEnabled || entityGetScheduler == null || entityRunAtFixedRate == null) return TaskHandle.EMPTY;

            Object scheduler = invokeEntityGetScheduler(entity);
            if (scheduler == null) return TaskHandle.EMPTY;

            TimerTask timerTask = new TimerTask(runnable, handleRef);
            Runnable trackedRetired = () -> {
                try {
                    if (retiredCallback != null && !isShutdownOrDisabled()) {
                        retiredCallback.run();
                    }
                } finally {
                    TaskHandle tracked = handleRef.get();
                    if (tracked != null) {
                        activeTasks.remove(tracked);
                    }
                }
            };
            Object scheduled = invokeEntityRunAtFixedRate(scheduler, timerTask,
                    trackedRetired, initial, period);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        handleRef.set(handle);
        track(handle);
        if (handle.isCancelled()) {
            activeTasks.remove(handle);
        }
        return handle;
    }

    public TaskHandle runAsync(Runnable runnable) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskAsynchronously(plugin, (Runnable) task));
        } else {
            if (!foliaEnabled || asyncRunNow == null) return TaskHandle.EMPTY;

            Object scheduled = invokeAsyncRunNow(task);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runAsyncLater(Runnable runnable, long delayTicks) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long safeDelay = Math.max(1L, delayTicks);

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, (Runnable) task, safeDelay));
        } else {
            if (!foliaEnabled || asyncRunDelayed == null) return TaskHandle.EMPTY;

            Object scheduled = invokeAsyncRunDelayed(task, ticksToMillisForLoad(safeDelay), TimeUnit.MILLISECONDS);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runAsyncLaterMillis(Runnable runnable, long delayMillis) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long safeMillis = Math.max(1L, delayMillis);

        OneShotTask task = new OneShotTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            long delayTicks = Math.max(1L, (safeMillis + 49L) / 50L);
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, (Runnable) task, delayTicks));
        } else {
            if (!foliaEnabled || asyncRunDelayed == null) return TaskHandle.EMPTY;

            Object scheduled = invokeAsyncRunDelayed(task, safeMillis, TimeUnit.MILLISECONDS);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        trackOneShot(handle, task);
        return handle;
    }

    public TaskHandle runAsyncTimer(Runnable runnable, long initialDelayTicks, long periodTicks) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long initial = Math.max(1L, initialDelayTicks);
        long period = Math.max(1L, periodTicks);

        TimerTask timerTask = new TimerTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, (Runnable) timerTask, initial, period));
        } else {
            if (!foliaEnabled || asyncRunAtFixedRate == null) return TaskHandle.EMPTY;

            Object scheduled = invokeAsyncRunAtFixedRate(timerTask,
                    ticksToMillisForLoad(initial), ticksToMillisForLoad(period), TimeUnit.MILLISECONDS);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        timerTask.handleRef.set(handle);
        track(handle);
        return handle;
    }

    public TaskHandle runAsyncTimerMillis(Runnable runnable, long initialDelayMillis, long periodMillis) {
        if (runnable == null || isShutdownOrDisabled()) return TaskHandle.EMPTY;
        long initialMillis = Math.max(1L, initialDelayMillis);
        long safePeriodMillis = Math.max(1L, periodMillis);

        TimerTask timerTask = new TimerTask(runnable);
        final TaskHandle handle;
        if (!foliaDetected) {
            long initialTicks = Math.max(1L, (initialMillis + 49L) / 50L);
            long periodTicks = Math.max(1L, (safePeriodMillis + 49L) / 50L);
            handle = runBukkitTask(() -> Bukkit.getScheduler().runTaskTimerAsynchronously(
                    plugin, (Runnable) timerTask, initialTicks, periodTicks));
        } else {
            if (!foliaEnabled || asyncRunAtFixedRate == null) return TaskHandle.EMPTY;

            Object scheduled = invokeAsyncRunAtFixedRate(timerTask, initialMillis, safePeriodMillis, TimeUnit.MILLISECONDS);
            if (scheduled == null) return TaskHandle.EMPTY;
            handle = new FoliaTaskHandle(scheduled, scheduledCancel, scheduledIsCancelled);
        }

        timerTask.handleRef.set(handle);
        track(handle);
        return handle;
    }

    private TaskHandle runBukkitTask(java.util.function.Supplier<BukkitTask> taskSupplier) {
        try {
            BukkitTask task = taskSupplier.get();
            return task != null ? new BukkitTaskHandle(task) : TaskHandle.EMPTY;
        } catch (RuntimeException ignored) {
            return TaskHandle.EMPTY;
        }
    }

    private long ticksToMillisForLoad(long ticks) {
        long safeTicks = Math.max(1L, ticks);
        return safeTicks > Long.MAX_VALUE / 50L ? Long.MAX_VALUE : safeTicks * 50L;
    }

    public static long ticksToMillis(long ticks, double estimatedTps) {
        long clampedTicks = Math.max(1L, ticks);
        double effectiveTps = (!Double.isFinite(estimatedTps) || estimatedTps <= 0.0D)
                ? 20.0D
                : Math.max(5.0D, Math.min(20.0D, estimatedTps));
        double msPerTick = 1000.0D / effectiveTps;
        double rawMillis = clampedTicks * msPerTick;
        if (!Double.isFinite(rawMillis) || rawMillis >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(1L, Math.round(rawMillis));
    }

    private Object invokeGlobalRun(Consumer<Object> callback) {
        try {
            return (Object) globalRun.invokeExact((Plugin) plugin, callback);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeGlobalRunDelayed(Consumer<Object> callback, long delayTicks) {
        try {
            return (Object) globalRunDelayed.invokeExact((Plugin) plugin, callback, delayTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeGlobalRunAtFixedRate(Consumer<Object> callback, long initialDelayTicks, long periodTicks) {
        try {
            return (Object) globalRunAtFixedRate.invokeExact((Plugin) plugin, callback, initialDelayTicks, periodTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeRegionRun(Location location, Consumer<Object> callback) {
        try {
            return (Object) regionRun.invokeExact((Plugin) plugin, location, callback);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeRegionRunDelayed(Location location, Consumer<Object> callback, long delayTicks) {
        try {
            return (Object) regionRunDelayed.invokeExact((Plugin) plugin, location, callback, delayTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeRegionRunAtFixedRate(Location location, Consumer<Object> callback, long initialDelayTicks, long periodTicks) {
        try {
            return (Object) regionRunAtFixedRate.invokeExact((Plugin) plugin, location, callback, initialDelayTicks, periodTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeEntityGetScheduler(Entity entity) {
        try {
            return (Object) entityGetScheduler.invokeExact(entity);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeEntityRun(Object scheduler, Consumer<Object> callback, Runnable retiredCallback) {
        try {
            return (Object) entityRun.invokeExact(scheduler, (Plugin) plugin, callback, retiredCallback);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeEntityRunDelayed(Object scheduler, Consumer<Object> callback,
                                          Runnable retiredCallback, long delayTicks) {
        try {
            return (Object) entityRunDelayed.invokeExact(scheduler, (Plugin) plugin, callback, retiredCallback, delayTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeEntityRunAtFixedRate(Object scheduler, Consumer<Object> callback,
                                              Runnable retiredCallback, long initialDelayTicks, long periodTicks) {
        try {
            return (Object) entityRunAtFixedRate.invokeExact(scheduler, (Plugin) plugin, callback,
                    retiredCallback, initialDelayTicks, periodTicks);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeAsyncRunNow(Consumer<Object> callback) {
        try {
            return (Object) asyncRunNow.invokeExact((Plugin) plugin, callback);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeAsyncRunDelayed(Consumer<Object> callback, long delay, TimeUnit unit) {
        try {
            return (Object) asyncRunDelayed.invokeExact((Plugin) plugin, callback, delay, unit);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object invokeAsyncRunAtFixedRate(Consumer<Object> callback, long initialDelay, long period, TimeUnit unit) {
        try {
            return (Object) asyncRunAtFixedRate.invokeExact((Plugin) plugin, callback, initialDelay, period, unit);
        } catch (Throwable e) {
            return schedulerFailure(e);
        }
    }

    private Object schedulerFailure(Throwable throwable) {
        if (throwable instanceof Error error) {
            throw error;
        }
        logFoliaBindingFailure(throwable.getClass().getSimpleName() + ": " + safeMessage(throwable));
        return null;
    }

    private boolean isShutdownOrDisabled() {
        return shuttingDown.get() || !plugin.isEnabled();
    }

    private void cancelAndUntrack(TaskHandle handle) {
        if (handle == null) {
            return;
        }
        activeTasks.remove(handle);
        try {
            handle.cancel();
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    private void trackOneShot(TaskHandle handle, OneShotTask task) {
        trackOneShot(handle, task.handleRef, task.completed);
    }

    private void trackOneShot(TaskHandle handle, AtomicReference<TaskHandle> handleRef, AtomicBoolean completed) {
        if (handle == null || handle.isCancelled()) return;
        handleRef.set(handle);
        if (completed.get()) {
            activeTasks.remove(handle);
            return;
        }
        track(handle);
        if (completed.get()) {
            activeTasks.remove(handle);
        }
    }

    private void track(TaskHandle handle) {
        if (handle == null || handle.isCancelled()) return;

        if (activeTasks.size() > 128) {
            activeTasks.removeIf(TaskHandle::isCancelled);
        }
        activeTasks.add(handle);
        if (isShutdownOrDisabled()) {
            cancelAndUntrack(handle);
        }
    }

    public void cancelAll() {
        shuttingDown.set(true);
        for (TaskHandle handle : activeTasks) {
            try {
                handle.cancel();
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        activeTasks.clear();
    }

    public interface TaskHandle {
        TaskHandle EMPTY = new TaskHandle() {
            @Override
            public void cancel() {
            }

            @Override
            public boolean isCancelled() {
                return true;
            }
        };

        void cancel();

        boolean isCancelled();
    }

    private record BukkitTaskHandle(BukkitTask task) implements TaskHandle {
        @Override
        public void cancel() {
            if (!task.isCancelled()) {
                task.cancel();
            }
        }

        @Override
        public boolean isCancelled() {
            return task.isCancelled();
        }
    }

    @SuppressWarnings("unchecked")
    static Consumer<Object> asConsumer(Runnable runnable) {
        if (runnable instanceof Consumer<?> consumer) {
            return (Consumer<Object>) consumer;
        }
        return ignored -> runnable.run();
    }

    private static Runnable asConsumerRunnable(Runnable runnable, Runnable cleanup) {
        return new CleanupConsumerRunnable(runnable, cleanup);
    }

    private static final class CleanupConsumerRunnable implements Runnable, Consumer<Object> {
        private final Runnable runnable;
        private final Runnable cleanup;

        private CleanupConsumerRunnable(Runnable runnable, Runnable cleanup) {
            this.runnable = runnable;
            this.cleanup = cleanup;
        }

        @Override
        public void accept(Object ignored) {
            run();
        }

        @Override
        public void run() {
            try {
                runnable.run();
            } finally {
                cleanup.run();
            }
        }
    }

    private final class OneShotTask implements Runnable, Consumer<Object> {
        private final Runnable action;
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicReference<TaskHandle> handleRef = new AtomicReference<>();

        private OneShotTask(Runnable action) {
            this.action = action;
        }

        @Override
        public void accept(Object ignored) {
            run();
        }

        @Override
        public void run() {
            try {
                if (!isShutdownOrDisabled()) {
                    action.run();
                }
            } finally {
                completed.set(true);
                TaskHandle tracked = handleRef.get();
                if (tracked != null) {
                    activeTasks.remove(tracked);
                }
            }
        }
    }

    private final class TimerTask implements Runnable, Consumer<Object> {
        private final Runnable action;
        private final AtomicReference<TaskHandle> handleRef;

        private TimerTask(Runnable action) {
            this(action, new AtomicReference<>());
        }

        private TimerTask(Runnable action, AtomicReference<TaskHandle> handleRef) {
            this.action = action;
            this.handleRef = handleRef;
        }

        @Override
        public void accept(Object ignored) {
            run();
        }

        @Override
        public void run() {
            if (isShutdownOrDisabled()) {
                cancelAndUntrack(handleRef.get());
                return;
            }
            action.run();
        }
    }

    private static final class FoliaTaskHandle implements TaskHandle {
        private final Object scheduledTask;
        private final MethodHandle cancelHandle;
        private final MethodHandle isCancelledHandle;
        private volatile boolean cancelled;

        private FoliaTaskHandle(Object scheduledTask,
                                MethodHandle cancelHandle,
                                MethodHandle isCancelledHandle) {
            this.scheduledTask = scheduledTask;
            this.cancelHandle = cancelHandle;
            this.isCancelledHandle = isCancelledHandle;
        }

        @Override
        public void cancel() {
            if (cancelled) return;
            cancelled = true;
            try {
                cancelHandle.invokeExact(scheduledTask);
            } catch (Throwable failure) {
                if (failure instanceof Error error) {
                    throw error;
                }
                if (failure instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public boolean isCancelled() {
            if (cancelled) return true;
            try {
                return (boolean) isCancelledHandle.invokeExact(scheduledTask);
            } catch (Throwable failure) {
                if (failure instanceof Error error) {
                    throw error;
                }
                if (failure instanceof RuntimeException) {
                    return true;
                }
                return true;
            }
        }
    }

    private record FoliaBindings(
            boolean valid,
            Object globalScheduler,
            Object regionScheduler,
            Object asyncScheduler,
            MethodHandle globalRun,
            MethodHandle globalRunDelayed,
            MethodHandle globalRunAtFixedRate,
            MethodHandle regionRun,
            MethodHandle regionRunDelayed,
            MethodHandle regionRunAtFixedRate,
            MethodHandle asyncRunNow,
            MethodHandle asyncRunDelayed,
            MethodHandle asyncRunAtFixedRate,
            MethodHandle entityGetScheduler,
            MethodHandle entityRun,
            MethodHandle entityRunDelayed,
            MethodHandle entityRunAtFixedRate,
            MethodHandle scheduledCancel,
            MethodHandle scheduledIsCancelled,
            MethodHandle globalTickThreadCheck
    ) {
        static FoliaBindings invalid() {
            return new FoliaBindings(
                    false, null, null, null,
                    null, null, null,
                    null, null, null,
                    null, null, null,
                    null, null, null, null,
                    null, null, null
            );
        }
    }
}

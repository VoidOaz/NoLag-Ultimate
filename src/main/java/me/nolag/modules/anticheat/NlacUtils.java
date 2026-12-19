package me.nolag.modules.anticheat;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicLong;

final class NlacUtils {
    static final long NO_GRACE = Long.MIN_VALUE;
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();
    private static final MethodHandles.Lookup PRIVATE_LOOKUP = MethodHandles.lookup();
    private static final MethodHandle OWNED_BY_REGION_WORLD_CHUNK = findOwnedByRegionWorldChunk();

    private NlacUtils() {
    }

    static long extendGrace(AtomicLong untilRef, long now, long durationNanos) {
        long until = now + durationNanos;
        if (until == NO_GRACE) {
            until = NO_GRACE + 1L;
        }
        while (true) {
            long current = untilRef.get();
            if (current != NO_GRACE && current - until >= 0L) {
                return current;
            }
            if (untilRef.compareAndSet(current, until)) {
                return until;
            }
        }
    }

    static boolean clearExpiredGrace(AtomicLong untilRef, long now) {
        long current = untilRef.get();
        if (current == NO_GRACE || now - current < 0L) {
            return false;
        }
        return untilRef.compareAndSet(current, NO_GRACE);
    }

    static boolean isGraceActive(long untilNanos, long now) {
        return untilNanos != NO_GRACE && now - untilNanos < 0L;
    }

    static long activeGraceUntil(long untilNanos, long now) {
        return isGraceActive(untilNanos, now) ? untilNanos : NO_GRACE;
    }

    static long activeGraceUntil(long currentUntil, long previousUntil, long now) {
        long activeCurrent = activeGraceUntil(currentUntil, now);
        if (previousUntil != NO_GRACE && now - previousUntil < 0L
                && (activeCurrent == NO_GRACE || previousUntil - activeCurrent > 0L)) {
            return previousUntil;
        }
        return activeCurrent;
    }

    static long minNanos(long a, long b) {
        return a - b <= 0L ? a : b;
    }

    static long maxNanos(long a, long b) {
        return a - b >= 0L ? a : b;
    }

    static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        if (method == null) {
            return null;
        }
        if (Modifier.isPublic(method.getModifiers())
                && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            return PUBLIC_LOOKUP.unreflect(method);
        }
        if (method.trySetAccessible()) {
            return PRIVATE_LOOKUP.unreflect(method);
        }
        return null;
    }

    static int floor(double value) {
        if (Double.isNaN(value)) return 0;
        if (value <= Integer.MIN_VALUE) return Integer.MIN_VALUE;
        if (value >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        int integer = (int) value;
        return value < integer ? integer - 1 : integer;
    }

    static double clamp(double value, double minimum, double maximum) {
        if (Double.isNaN(value)) return minimum;
        return Math.max(minimum, Math.min(maximum, value));
    }

    static int clampInt(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static boolean isOwnedByCurrentRegion(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return false;
        }
        if (OWNED_BY_REGION_WORLD_CHUNK == null) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
        try {
            return (boolean) OWNED_BY_REGION_WORLD_CHUNK.invokeExact(world, chunkX, chunkZ);
        } catch (Error error) {
            throw error;
        } catch (Throwable ignored) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
    }

    private static MethodHandle findOwnedByRegionWorldChunk() {
        try {
            return PUBLIC_LOOKUP.findStatic(
                    Bukkit.class,
                    "isOwnedByCurrentRegion",
                    MethodType.methodType(boolean.class, World.class, int.class, int.class));
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError ignored) {
            return null;
        }
    }
}

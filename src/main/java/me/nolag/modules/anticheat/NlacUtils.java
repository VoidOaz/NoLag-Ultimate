package me.nolag.modules.anticheat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicReference;

final class NlacUtils {
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();
    private static final MethodHandles.Lookup PRIVATE_LOOKUP = MethodHandles.lookup();

    private NlacUtils() {
    }

    record GraceState(long untilNanos) {
        static final GraceState NONE = new GraceState(Long.MIN_VALUE);
    }

    static GraceState extendGrace(AtomicReference<GraceState> stateRef, long now, long durationNanos) {
        long until = now + durationNanos;
        if (until == Long.MIN_VALUE) {
            until = Long.MIN_VALUE + 1L;
        }
        long targetUntil = until;
        return stateRef.updateAndGet(current ->
                current.untilNanos() != Long.MIN_VALUE && current.untilNanos() - targetUntil >= 0L
                        ? current
                        : new GraceState(targetUntil));
    }

    static boolean clearExpiredGrace(AtomicReference<GraceState> stateRef, long now) {
        GraceState current = stateRef.get();
        if (current.untilNanos() == Long.MIN_VALUE || now - current.untilNanos() < 0L) {
            return false;
        }
        return stateRef.compareAndSet(current, GraceState.NONE);
    }

    static boolean isGraceActive(GraceState state, long now) {
        return state != null && state.untilNanos() != Long.MIN_VALUE && now - state.untilNanos() < 0L;
    }

    static long activeGraceUntil(GraceState state, long now) {
        return isGraceActive(state, now) ? state.untilNanos() : Long.MIN_VALUE;
    }

    static long activeGraceUntil(GraceState state, long previousUntil, long now) {
        long currentUntil = activeGraceUntil(state, now);
        if (previousUntil != Long.MIN_VALUE && now - previousUntil < 0L
                && (currentUntil == Long.MIN_VALUE || previousUntil - currentUntil > 0L)) {
            return previousUntil;
        }
        return currentUntil;
    }

    static long minNanos(long a, long b) {
        return a - b <= 0L ? a : b;
    }

    static long maxNanos(long a, long b) {
        return a - b >= 0L ? a : b;
    }

    static boolean isBeforeNanos(long a, long b) {
        return a - b < 0L;
    }

    static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        if (Modifier.isPublic(method.getModifiers())
                && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            return PUBLIC_LOOKUP.unreflect(method);
        }
        if (method.trySetAccessible()) {
            return PRIVATE_LOOKUP.unreflect(method);
        }
        return PUBLIC_LOOKUP.unreflect(method);
    }

    static int floor(double value) {
        if (Double.isNaN(value)) return 0;
        if (value <= Integer.MIN_VALUE) return Integer.MIN_VALUE;
        if (value >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        int integer = (int) value;
        return value < integer ? integer - 1 : integer;
    }

    static double clamp(double value, double minimum, double maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static int clampInt(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}

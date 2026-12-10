package me.nolag.modules.anticheat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicReference;

final class NlacUtils {
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();

    private NlacUtils() {
    }

    record GraceState(boolean active, long untilNanos) {
        static final GraceState NONE = new GraceState(false, Long.MIN_VALUE);
    }

    static GraceState extendGrace(AtomicReference<GraceState> stateRef, long now, long durationNanos) {
        long until = now + durationNanos;
        return stateRef.updateAndGet(current ->
                current.active() && current.untilNanos() - until >= 0L
                        ? current
                        : new GraceState(true, until));
    }

    static boolean clearExpiredGrace(AtomicReference<GraceState> stateRef, long now) {
        GraceState current = stateRef.get();
        if (!current.active() || now - current.untilNanos() < 0L) {
            return false;
        }
        return stateRef.compareAndSet(current, GraceState.NONE);
    }

    static boolean isGraceActive(GraceState state, long now) {
        return state != null && state.active() && now - state.untilNanos() < 0L;
    }

    static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        if (Modifier.isPublic(method.getModifiers())
                && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            return PUBLIC_LOOKUP.unreflect(method);
        }
        if (method.trySetAccessible()) {
            return MethodHandles.lookup().unreflect(method);
        }
        return PUBLIC_LOOKUP.unreflect(method);
    }

    static int floor(double value) {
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

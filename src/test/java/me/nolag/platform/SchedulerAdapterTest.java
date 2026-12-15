package me.nolag.platform;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SchedulerAdapterTest {

    @Test
    void convertsTicksUsingNominalRateWhenHealthyOrUnavailable() {
        assertEquals(1_000L, SchedulerAdapter.ticksToMillis(20L, 20.0D));
        assertEquals(1_000L, SchedulerAdapter.ticksToMillis(20L, Double.NaN));
        assertEquals(1_000L, SchedulerAdapter.ticksToMillis(20L, 0.0D));
        assertEquals(50L, SchedulerAdapter.ticksToMillis(0L, 20.0D));
    }

    @Test
    void scalesTickDelaysUpUnderLowTpsWithFloorClamp() {
        assertEquals(2_000L, SchedulerAdapter.ticksToMillis(20L, 10.0D));
        assertEquals(4_000L, SchedulerAdapter.ticksToMillis(20L, 5.0D));
        assertEquals(4_000L, SchedulerAdapter.ticksToMillis(20L, 1.0D));
    }

    @Test
    void asConsumerAdaptsPlainRunnableWithoutThrowing() {
        AtomicInteger count = new AtomicInteger();
        Consumer<Object> consumer = SchedulerAdapter.asConsumer(count::incrementAndGet);
        consumer.accept(new Object());
        assertEquals(1, count.get());
    }
}

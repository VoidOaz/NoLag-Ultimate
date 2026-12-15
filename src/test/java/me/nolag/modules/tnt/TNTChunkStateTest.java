package me.nolag.modules.tnt;

import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TNTChunkStateTest {

    @Test
    void registersEachEntityOnce() {
        TNTChunkState state = new TNTChunkState();
        UUID id = UUID.randomUUID();

        state.register(id);
        state.register(id);

        assertEquals(1, state.count());
    }

    @Test
    void unregisterRemovesOnlyTrackedEntities() {
        TNTChunkState state = new TNTChunkState();
        UUID id = UUID.randomUUID();
        state.register(id);

        state.unregister(id);
        state.unregister(id);

        assertEquals(0, state.count());
    }

    @Test
    void overflowKeepsTheChunkCountedWithoutAnEntityId() {
        TNTChunkState state = new TNTChunkState();
        UUID id = UUID.randomUUID();
        state.register(id);
        state.addOverflow();

        assertEquals(2, state.count());
        assertEquals(1, state.entities().size());

        state.unregister(id);
        assertEquals(1, state.count());
    }

    @Test
    void overflowDecrementsAndReconcilesWithoutUnderflowing() {
        TNTChunkState state = new TNTChunkState();
        state.addOverflow();
        state.addOverflow();
        state.addOverflow();

        assertEquals(3, state.overflow());
        assertTrue(state.decrementOverflow());
        assertEquals(2, state.overflow());

        state.capOverflowTo(1);
        assertEquals(1, state.overflow());

        assertTrue(state.decrementOverflow());
        assertFalse(state.decrementOverflow());
        assertEquals(0, state.overflow());
        assertEquals(0, state.count());
    }

    @Test
    void explosionDropYieldScalesGraduallyWithoutWipingAllDrops() {
        assertEquals(1.0f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 80, 120, 0.35f), 1e-6f);
        assertEquals(1.0f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 120, 120, 0.35f), 1e-6f);
        assertEquals(0.675f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 180, 120, 0.35f), 1e-4f);
        assertEquals(0.35f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 240, 120, 0.35f), 1e-6f);
        assertEquals(0.20f, TNTProtectionModule.computeAdjustedExplosionYield(0.20f, 240, 120, 0.35f), 1e-6f);
    }

    @Test
    void trackedSweepIndexSupportsInterleavedRemovalsAndCyclicalSweeps() {
        TNTProtectionModule.TrackedSweepIndex index = new TNTProtectionModule.TrackedSweepIndex();
        UUID a = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID b = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID c = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID d = UUID.fromString("00000000-0000-0000-0000-000000000004");
        UUID e = UUID.fromString("00000000-0000-0000-0000-000000000005");

        index.add(a);
        index.add(b);
        index.add(c);
        index.add(d);
        assertEquals(4, index.size());

        List<UUID> firstBatch = index.nextBatch(2);
        assertEquals(List.of(a, b), firstBatch);

        index.remove(a);
        index.remove(c);
        index.add(e);
        assertEquals(3, index.size());

        Set<UUID> swept = new HashSet<>();
        swept.addAll(index.nextBatch(2));
        swept.addAll(index.nextBatch(2));
        assertEquals(Set.of(b, d, e), swept);

        index.clear();
        assertEquals(0, index.size());
        assertEquals(List.of(), index.nextBatch(4));
    }

    @Test
    void sameChunkMoveDetectsChunkBoundariesCorrectly() {
        World worldA = createDummyWorld("world_a");
        World worldB = createDummyWorld("world_b");

        assertTrue(TNTProtectionModule.isSameChunkMove(
                new Location(worldA, 0.2D, 64.0D, 0.2D),
                new Location(worldA, 15.9D, 80.0D, 15.9D)));
        assertFalse(TNTProtectionModule.isSameChunkMove(
                new Location(worldA, 15.9D, 64.0D, 15.9D),
                new Location(worldA, 16.0D, 64.0D, 15.9D)));
        assertFalse(TNTProtectionModule.isSameChunkMove(
                new Location(worldA, -0.1D, 64.0D, 0.0D),
                new Location(worldA, 0.0D, 64.0D, 0.0D)));
        assertFalse(TNTProtectionModule.isSameChunkMove(
                new Location(worldA, 8.0D, 64.0D, 8.0D),
                new Location(worldB, 8.0D, 64.0D, 8.0D)));
        assertFalse(TNTProtectionModule.isSameChunkMove(
                null,
                new Location(worldA, 8.0D, 64.0D, 8.0D)));
        assertFalse(TNTProtectionModule.isSameChunkMove(
                new Location(null, 8.0D, 64.0D, 8.0D),
                new Location(null, 8.0D, 64.0D, 8.0D)));
    }

    private static World createDummyWorld(String name) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> name;
                    case "getName" -> name;
                    default -> null;
                });
    }
}

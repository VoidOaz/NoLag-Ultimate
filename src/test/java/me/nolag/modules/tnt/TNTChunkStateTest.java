package me.nolag.modules.tnt;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    void explosionDropYieldScalesGraduallyWithoutWipingAllDrops() {
        assertEquals(1.0f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 80, 120, 0.35f), 1e-6f);
        assertEquals(1.0f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 120, 120, 0.35f), 1e-6f);
        assertEquals(0.675f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 180, 120, 0.35f), 1e-4f);
        assertEquals(0.35f, TNTProtectionModule.computeAdjustedExplosionYield(1.0f, 240, 120, 0.35f), 1e-6f);
        assertEquals(0.20f, TNTProtectionModule.computeAdjustedExplosionYield(0.20f, 240, 120, 0.35f), 1e-6f);
    }
}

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
}

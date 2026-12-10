package me.nolag.modules.netty;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NettyAdapterFactoryTest {

    @Test
    void verifiedRangeMapsToTheVerifiedProfile() {
        assertEquals("PAPER_1_21_VERIFIED", NettyAdapterFactory.selectProfile(1, 21, 0).name());
        assertEquals("PAPER_1_21_VERIFIED", NettyAdapterFactory.selectProfile(1, 21, 8).name());
    }

    @Test
    void newerTargetsMapToTheCompatibleProfile() {
        assertEquals("PAPER_1_21_COMPATIBLE", NettyAdapterFactory.selectProfile(1, 21, 9).name());
        assertEquals("PAPER_1_21_COMPATIBLE", NettyAdapterFactory.selectProfile(26, 0, 0).name());
    }

    @Test
    void otherTargetsFallBackToTheReflectiveProfile() {
        assertEquals("GENERIC_REFLECTIVE_FALLBACK", NettyAdapterFactory.selectProfile(1, 20, 4).name());
        assertEquals("GENERIC_REFLECTIVE_FALLBACK", NettyAdapterFactory.selectProfile(1, 22, 0).name());
        assertEquals("GENERIC_REFLECTIVE_FALLBACK", NettyAdapterFactory.selectProfile(-1, -1, -1).name());
    }
}

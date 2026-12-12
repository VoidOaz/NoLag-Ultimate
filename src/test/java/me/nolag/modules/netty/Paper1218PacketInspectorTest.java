package me.nolag.modules.netty;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Paper1218PacketInspectorTest {

    public static abstract class ServerboundMovePlayerPacket {
        private final double x;
        private final double y;
        private final double z;
        private final float yRot;
        private final float xRot;
        private final boolean hasPos;
        private final boolean hasRot;

        ServerboundMovePlayerPacket(double x, double y, double z, float yRot, float xRot, boolean hasPos, boolean hasRot) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yRot = yRot;
            this.xRot = xRot;
            this.hasPos = hasPos;
            this.hasRot = hasRot;
        }

        public double getX(double fallback) {
            return hasPos ? x : fallback;
        }

        public double getY(double fallback) {
            return hasPos ? y : fallback;
        }

        public double getZ(double fallback) {
            return hasPos ? z : fallback;
        }

        public float getYRot(float fallback) {
            return hasRot ? yRot : fallback;
        }

        public float getXRot(float fallback) {
            return hasRot ? xRot : fallback;
        }

        public boolean hasPosition() {
            return hasPos;
        }

        public boolean hasRotation() {
            return hasRot;
        }

        static final class Pos extends ServerboundMovePlayerPacket {
            Pos(double x, double y, double z) {
                super(x, y, z, 0.0f, 0.0f, true, false);
            }
        }

        static final class Rot extends ServerboundMovePlayerPacket {
            Rot(float yRot, float xRot) {
                super(Double.NaN, Double.NaN, Double.NaN, yRot, xRot, false, true);
            }
        }
    }

    @Test
    void movementInspectorValidatesSubclassesWithoutFalsePositives() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();

        assertFalse(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Pos(100.0, 64.0, -200.0)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Pos(Double.NaN, 64.0, 0.0)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Pos(35_000_000.0, 64.0, 0.0)));

        assertFalse(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(90.0f, -45.0f)));
        assertFalse(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(360.0f, 90.0f)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(0.0f, 95.0f)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(0.0f, -95.0f)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(200_000.0f, 0.0f)));
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(Float.POSITIVE_INFINITY, 0.0f)));
    }

    static final class ServerboundChatPacket {
        public String message() { return "hello"; }
    }

    static final class ServerboundChatCommandPacket {
        public String command() { return "help"; }
    }

    static final class ServerboundSetCommandBlockPacket {
        public String command() { return "say hi"; }
    }

    static final class ServerboundCommandSuggestionPacket {
        public String command() { return "help"; }
    }

    @Test
    void normalChatAndCommandPacketsSkipDeepReflectiveCrashInspection() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();

        assertFalse(inspector.profileFor(new ServerboundChatPacket()).crashProne());
        assertFalse(inspector.profileFor(new ServerboundChatCommandPacket()).crashProne());
        assertTrue(inspector.profileFor(new ServerboundSetCommandBlockPacket()).crashProne());
        assertTrue(inspector.profileFor(new ServerboundCommandSuggestionPacket()).crashProne());
        assertTrue(inspector.profileFor(new ServerboundCommandSuggestionPacket()).tabComplete());
    }

    static final class ServerboundKeepAlivePacket {
        private final long id = 1L;
    }

    static final class ServerboundCustomPayloadPacket {
        private final byte[] payload;

        ServerboundCustomPayloadPacket(byte[] payload) {
            this.payload = payload;
        }
    }

    @Test
    void criticalSyncPacketsAreExemptedFromFloodDropsAndCrashInspectionWorks() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();

        assertTrue(inspector.profileFor(new ServerboundKeepAlivePacket()).criticalSync());
        assertTrue(inspector.profileFor(new ServerboundMovePlayerPacket.Pos(0.0, 64.0, 0.0)).criticalSync());
        assertFalse(inspector.profileFor(new ServerboundChatPacket()).criticalSync());
        assertFalse(inspector.profileFor(new ServerboundCommandSuggestionPacket()).criticalSync());
        assertFalse(inspector.isLikelyCrashPacket(new ServerboundCustomPayloadPacket(new byte[32]), 32768));
        assertTrue(inspector.isLikelyCrashPacket(new ServerboundCustomPayloadPacket(new byte[4096]), 1024));
    }

    @Test
    void evictBoundedPassAbortsWhenResetGenerationChanges() {
        Map<String, NettyProtectionModule.IpConnectionBucket> buckets = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger trackedCount = new AtomicInteger(1);
        AtomicLong resetGen = new AtomicLong(2L);

        buckets.put("1.2.3.4", new NettyProtectionModule.IpConnectionBucket(10, 0L));
        queue.offer("1.2.3.4");

        int evicted = NettyProtectionModule.evictBoundedPass(
                buckets, queue, trackedCount, resetGen, 1L,
                1, 100_000_000_000L, 30_000_000_000L, 2_000_000_000L, 16, 4);
        assertEquals(0, evicted);
        assertEquals(1, trackedCount.get());
        assertEquals(1, buckets.size());
    }

    @Test
    void resetGenerationMismatchPreventsStaleTrackedCountDecrement() {
        AtomicInteger trackedCount = new AtomicInteger(1);
        NettyProtectionModule.IpConnectionBucket staleBucket =
                new NettyProtectionModule.IpConnectionBucket(10, 0L, 1L);
        NettyProtectionModule.IpConnectionBucket currentBucket =
                new NettyProtectionModule.IpConnectionBucket(10, 0L, 2L);

        assertFalse(NettyProtectionModule.decrementTrackedIfGenerationMatches(trackedCount, staleBucket, 2L));
        assertEquals(1, trackedCount.get());

        assertTrue(NettyProtectionModule.decrementTrackedIfGenerationMatches(trackedCount, currentBucket, 2L));
        assertEquals(0, trackedCount.get());
    }
}

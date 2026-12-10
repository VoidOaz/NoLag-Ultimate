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
        assertTrue(inspector.isInvalidMovementPacket(new ServerboundMovePlayerPacket.Rot(Float.POSITIVE_INFINITY, 0.0f)));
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
}

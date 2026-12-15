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

    public static abstract class ServerboundMoveVehiclePacket {
    }

    static final class UnsupportedVehicleMovePacket extends ServerboundMoveVehiclePacket {
    }

    @Test
    void unsupportedMovementPacketsAreReportedOncePerClass() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();
        UnsupportedVehicleMovePacket unsupported = new UnsupportedVehicleMovePacket();

        assertEquals(Paper1218PacketInspector.MovementVerdict.UNSUPPORTED,
                inspector.inspectMovementPacket(unsupported));
        assertFalse(inspector.isInvalidMovementPacket(unsupported));
        assertTrue(inspector.markUnsupportedMovementLogged(UnsupportedVehicleMovePacket.class));
        assertFalse(inspector.markUnsupportedMovementLogged(UnsupportedVehicleMovePacket.class));
    }

    @Test
    void packetProfileMarksOnlyMovementPacketsForMovementInspection() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();

        assertTrue(inspector.profileFor(new ServerboundMovePlayerPacket.Pos(0.0, 64.0, 0.0)).movementPacket());
        assertTrue(inspector.profileFor(new ServerboundMovePlayerPacket.Rot(0.0f, 0.0f)).movementPacket());
        assertTrue(inspector.profileFor(new UnsupportedVehicleMovePacket()).movementPacket());
        assertFalse(inspector.profileFor(new ServerboundChatPacket()).movementPacket());
        assertFalse(inspector.profileFor(new ServerboundKeepAlivePacket()).movementPacket());
        assertFalse(inspector.profileFor(new ServerboundCustomPayloadPacket(new byte[8])).movementPacket());
    }

    static final class ServerboundContainerClickPacket {
    }

    static final class ServerboundPlayerActionPacket {
    }

    static final class ServerboundSetCarriedItemPacket {
    }

    static final class ServerboundUseItemOnPacket {
    }

    static final class ServerboundInteractPacket {
    }

    @Test
    void gameplaySyncPacketsAreNeverDroppedByRateThrottle() {
        Paper1218PacketInspector inspector = new Paper1218PacketInspector();

        assertTrue(inspector.profileFor(new ServerboundContainerClickPacket()).criticalSync());
        assertTrue(inspector.profileFor(new ServerboundPlayerActionPacket()).criticalSync());
        assertTrue(inspector.profileFor(new ServerboundSetCarriedItemPacket()).criticalSync());
        assertTrue(inspector.profileFor(new ServerboundUseItemOnPacket()).criticalSync());
        assertTrue(inspector.profileFor(new ServerboundInteractPacket()).criticalSync());

        assertFalse(inspector.profileFor(new ServerboundChatPacket()).criticalSync());
        assertFalse(inspector.profileFor(new ServerboundCommandSuggestionPacket()).criticalSync());
        assertFalse(inspector.profileFor(new ServerboundCustomPayloadPacket(new byte[8])).criticalSync());
    }

    @Test
    void preLoginThrottleSkipsUnforwardedTrustedProxyButThrottlesForwardedClients() throws Exception {
        java.net.InetAddress proxyIp = java.net.InetAddress.getByName("198.51.100.10");
        java.net.InetAddress clientIp = java.net.InetAddress.getByName("203.0.113.42");
        java.util.Set<String> emptyWhitelist = java.util.Set.of();
        java.util.Set<String> trustedProxies = java.util.Set.of("198.51.100.10");

        assertTrue(NettyProtectionModule.shouldSkipPreLoginThrottle(
                false, clientIp, clientIp, emptyWhitelist, trustedProxies, false, false));

        assertTrue(NettyProtectionModule.shouldSkipPreLoginThrottle(
                true, proxyIp, proxyIp, emptyWhitelist, trustedProxies, false, false));

        assertFalse(NettyProtectionModule.shouldSkipPreLoginThrottle(
                true, clientIp, proxyIp, emptyWhitelist, trustedProxies, false, false));

        assertFalse(NettyProtectionModule.shouldSkipPreLoginThrottle(
                true, clientIp, clientIp, emptyWhitelist, trustedProxies, false, false));
    }

    @Test
    void drainExpiredEvictionQueuePassDoesNotStarveBehindActiveHeadEntries() {
        Map<String, NettyProtectionModule.IpConnectionBucket> buckets = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger trackedCount = new AtomicInteger();
        AtomicLong resetGen = new AtomicLong(1L);
        long ttlNanos = 10_000_000_000L;
        long now = 100_000_000_000L;

        for (int i = 0; i < 80; i++) {
            String activeIp = "10.0.0." + i;
            buckets.put(activeIp, new NettyProtectionModule.IpConnectionBucket(10, now - 1_000_000_000L, 1L));
            queue.offer(activeIp);
            trackedCount.incrementAndGet();
        }
        String expiredIp = "192.0.2.99";
        buckets.put(expiredIp, new NettyProtectionModule.IpConnectionBucket(10, now - 50_000_000_000L, 1L));
        queue.offer(expiredIp);
        trackedCount.incrementAndGet();

        NettyProtectionModule.drainExpiredEvictionQueuePass(
                buckets, queue, trackedCount, resetGen, 1L, now, ttlNanos, 256);

        assertFalse(buckets.containsKey(expiredIp));
        assertEquals(80, buckets.size());
        assertEquals(80, trackedCount.get());
    }
}

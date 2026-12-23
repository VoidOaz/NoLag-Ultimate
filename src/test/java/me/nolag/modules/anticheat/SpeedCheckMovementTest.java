package me.nolag.modules.anticheat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class SpeedCheckMovementTest {
    @Test
    void ordinarySprintReceivesConservativeMovementTolerance() {
        double threshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, true, false, 0.0D, false);

        assertTrue(threshold > 0.30D);
        assertTrue(threshold < 0.40D);
    }

    @Test
    void sprintJumpTakeoffReceivesAdditionalAllowance() {
        double runningThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, true, false, 0.0D, false);
        double jumpThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, true, true, 0.42D, false);

        assertTrue(jumpThreshold > runningThreshold);
    }

    @Test
    void threeBlockOverheadSprintJumpReceivesLargestAllowance() {
        double openJumpThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, true, true, 0.42D, false);
        double overheadJumpThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, true, true, 0.42D, true);

        assertTrue(overheadJumpThreshold > openJumpThreshold);
    }

    @Test
    void nonSprintJumpDoesNotReceiveSprintJumpAllowance() {
        double normalJumpThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, false, true, 0.42D, true);
        double ordinaryThreshold = SpeedCheck.computeHorizontalDistanceThreshold(
                0.30D, 0.05D, 1.0D, false, false, 0.0D, false);

        assertTrue(normalJumpThreshold == ordinaryThreshold);
    }
    @Test
    void movementViolationsAreEligibleForServerSideEnforcement() {
        assertTrue(SpeedCheck.isSpeedMovementFailure("HorizontalSpeed"));
        assertTrue(SpeedCheck.isSpeedMovementFailure("HorizontalSpeedWindow"));
        assertTrue(SpeedCheck.isSpeedMovementFailure("AirSpeed"));
        assertTrue(SpeedCheck.isSpeedMovementFailure("TeleportDelta"));
    }

    @Test
    void timerViolationsDoNotTriggerMovementSetbacks() {
        assertTrue(!SpeedCheck.isSpeedMovementFailure("Timer"));
    }
}

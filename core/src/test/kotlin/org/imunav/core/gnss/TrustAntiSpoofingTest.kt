package org.imunav.core.gnss

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Covers altitude-jump, overpowering C/N0, and IMU standstill vs. GPS motion spoofing checks. */
class TrustAntiSpoofingTest {
    private val healthyGnss = GnssSnapshot(20, 12, 35f, 5f, 30f, -2f, 0, 0)

    private fun gps(t: Long, lat: Double = 50.45, lon: Double = 30.52, alt: Double = 150.0, speed: Float = 10f) =
        RawFix(FixSource.GPS, 1_700_000_000_000L + t, t, lat, lon, alt, speed, 0f, 5f, 3f, null, false)

    @Test
    fun verticalJumpIsFlaggedSuspectWithoutRejectingGradualClimbs() {
        val classifier = TrustClassifier()
        val first = gps(1_000, alt = 150.0)
        assertEquals(TrustLevel.GOOD, classifier.evaluate(first, null, null, healthyGnss.copy(elapsedMs = 900), false, null, first.timeMs).level)

        val climb = gps(2_000, alt = 158.0)
        assertEquals(TrustLevel.GOOD, classifier.evaluate(climb, first, null, healthyGnss.copy(elapsedMs = 1_900), false, null, climb.timeMs).level)

        val spoofedJump = gps(3_000, alt = 380.0)
        val verdict = classifier.evaluate(spoofedJump, climb, null, healthyGnss.copy(elapsedMs = 2_900), false, null, spoofedJump.timeMs)
        assertEquals(TrustLevel.SUSPECT, verdict.level)
        assertTrue(verdict.reasons.any { it.startsWith("alt_jump=") }, verdict.reasons.toString())
    }

    @Test
    fun overpoweringMeanCn0FlagsSuspect() {
        val classifier = TrustClassifier()
        val fix = gps(1_000)
        val verdict = classifier.evaluate(fix, null, null, healthyGnss.copy(meanCn0Used = 52f, elapsedMs = 900), false, null, fix.timeMs)
        assertEquals(TrustLevel.SUSPECT, verdict.level)
        assertTrue(verdict.reasons.any { it.startsWith("cn0_high=") }, verdict.reasons.toString())
    }

    @Test
    fun imuStandstillContradictingMovingGpsFlagsSuspectAndRespectsFreshness() {
        var wall = 1_700_000_000_000L
        val hub = PositioningHub(wallClock = { wall })
        hub.onGnssStatus(20, 12, 35f, 5f, 30f, 0, 900)
        hub.onImuStopped(true, 950)

        // Fresh IMU standstill + GPS reporting 12 m/s -> SUSPECT.
        wall = 1_700_000_001_000L
        val movingWhileStopped = hub.onFix(gps(1_000, speed = 12f))
        assertEquals(TrustLevel.SUSPECT, movingWhileStopped?.level)
        assertTrue(movingWhileStopped?.reasons?.contains("imu_standstill") == true)

        // Fresh IMU standstill + GPS reporting 0 m/s -> GOOD.
        hub.onGnssStatus(20, 12, 35f, 5f, 30f, 0, 1_900)
        hub.onImuStopped(true, 1_950)
        wall = 1_700_000_002_000L
        assertEquals(TrustLevel.GOOD, hub.onFix(gps(2_000, speed = 0f))?.level)

        // Stale IMU standstill (> 3 s old) must not falsely flag a genuinely moving car.
        hub.onGnssStatus(20, 12, 35f, 5f, 30f, 0, 6_900)
        wall = 1_700_000_007_000L
        assertEquals(TrustLevel.GOOD, hub.onFix(gps(7_000, lat = 50.45054, speed = 12f))?.level)
    }
}

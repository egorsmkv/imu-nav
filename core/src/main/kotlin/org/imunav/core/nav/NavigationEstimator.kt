package org.imunav.core.nav

import org.imunav.core.gnss.PositioningSnapshot
import org.imunav.core.imu.TurnEvidence

/** Position owner selected before a trip; each backend uses the selected travel mode's motion model. */
enum class NavigationEstimator {
    KOTLIN,
    NATIVE_KALMAN,
}

/** Published route state with nonnegative forward speed; backends retain signed velocity internally. */
data class RouteEstimate(val positionM: Double, val speedMps: Double, val safetyRadiusM: Double, val gpsPositionAccepted: Boolean, val gpsSpeedAccepted: Boolean = false) {
    val valid: Boolean
        get() = positionM.isFinite() && speedMps.isFinite() && speedMps >= 0.0 && safetyRadiusM.isFinite() && safetyRadiusM >= 0.0
}

/** Barometric terrain match forwarded to the native estimator for NIS-gated fusion. */
data class TerrainEvidence(val positionM: Double, val sigmaM: Double, val elapsedMs: Long)

/** Android supplies JNI; tests can supply deterministic estimates without loading native code. */
fun interface RouteEstimateProvider {
    /** Null means unavailable (for example while restoring route geometry), never permission to dead reckon twice. */
    fun estimate(nowMs: Long, positioning: PositioningSnapshot, motion: MotionEvidence?, turn: TurnEvidence?): RouteEstimate?

    /** Extended tick passing optional barometer terrain evidence and jam-recovery state. */
    fun estimate(nowMs: Long, positioning: PositioningSnapshot, motion: MotionEvidence?, turn: TurnEvidence?, terrain: TerrainEvidence?, jamRecovering: Boolean): RouteEstimate? =
        estimate(nowMs, positioning, motion, turn)
}

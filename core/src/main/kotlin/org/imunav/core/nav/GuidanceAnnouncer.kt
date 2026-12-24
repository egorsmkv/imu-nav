package org.imunav.core.nav

import org.imunav.core.route.ManeuverType
import org.imunav.core.route.Step
import org.imunav.core.route.TravelMode
import kotlin.math.max

/** Shared voice/haptic state; either position owner must announce from the same published progress. */
internal class GuidanceAnnouncer(private val listener: NavListener, private val say: (String, Boolean) -> Unit) {
    private val announced = HashSet<Int>()
    private var gpsLostAnnounced = false
    private var arrivedAnnounced = false

    fun resetTrip() {
        gpsLostAnnounced = false
    }

    fun resetRoute() {
        announced.clear()
        arrivedAnnounced = false
    }

    /** Arrival and GPS transitions precede maneuver announcements, with one alert per distance level. */
    fun announce(state: GuidanceState, phrases: Phrases, speedMps: Double, gpsUsed: Boolean) {
        if (state.arrived) {
            if (!arrivedAnnounced) {
                arrivedAnnounced = true
                listener.onAlert(NavAlert.ARRIVED)
                say(phrases.arrived(), false)
            }
            return
        }
        if (state.source.isGps && gpsLostAnnounced) {
            gpsLostAnnounced = false
            listener.onAlert(NavAlert.GPS_RESTORED)
            say(phrases.gpsRestored(), false)
        } else if (!state.source.isGps && state.source != PositionSource.NONE && gpsUsed && !gpsLostAnnounced && state.blindS >= 5) {
            gpsLostAnnounced = true
            listener.onAlert(NavAlert.GPS_LOST)
            say(phrases.gpsLost(), false)
        }
        val step = state.nextStep
        val next = state.nextStepIndex
        if (step == null || next < 0) return
        val announceAt = thresholds(state.travelMode, speedMps)
        val level = announceAt.indexOfLast { state.distToNextM <= it }
        if (level < 0) return
        // Each (step, distance level) is announced once; key = step × 10 + level.
        val key = next * 10 + level
        if (key in announced) return
        for (skipped in 0..level) announced += next * 10 + skipped
        // "In 1 km…" is pointless in slow city traffic (below 50 km/h).
        if (state.travelMode == TravelMode.CAR && level == 0 && speedMps < 14.0) return
        when (level) {
            announceAt.lastIndex -> listener.onAlert(NavAlert.TURN_NOW)
            announceAt.lastIndex - 1 -> listener.onAlert(NavAlert.TURN_SOON)
        }
        val distanceM = if (level == announceAt.lastIndex) null else state.distToNextM
        val closeThen = closeThenStep(state, next, level, announceAt.lastIndex)
        val text = if (closeThen != null) phrases.maneuverThen(step, distanceM, closeThen) else phrases.maneuver(step, distanceM)
        say(text, level >= announceAt.lastIndex - 1)
    }

    /**
     * Car prompts grow smoothly with speed so highway exits are not announced 1.3 s before the ramp,
     * while city speeds keep the classic 1000 / 400 / 150 / 40 m distances.
     */
    private fun thresholds(mode: TravelMode, speedMps: Double): List<Double> {
        if (mode == TravelMode.FOOT) return WALK_ANNOUNCE_AT_M
        val speed = if (speedMps.isFinite() && speedMps > 0.0) speedMps else 0.0
        return listOf(
            max(1000.0, speed * 35.0).coerceAtMost(1500.0),
            max(400.0, speed * 16.0).coerceAtMost(600.0),
            max(150.0, speed * 8.0).coerceAtMost(280.0),
            max(40.0, speed * 3.5).coerceAtMost(120.0),
        )
    }

    /** Include the following maneuver only on the final two prompts when it follows immediately after. */
    private fun closeThenStep(state: GuidanceState, nextIndex: Int, level: Int, lastLevel: Int): Step? {
        if (level < lastLevel - 1) return null
        val then = state.thenStep ?: return null
        if (then.type == ManeuverType.DEPART) return null
        val route = state.route ?: return null
        val thenIndex = nextIndex + 1
        if (thenIndex !in route.steps.indices) return null
        val gapM = route.stepS(thenIndex) - route.stepS(nextIndex)
        val maxGapM = if (state.travelMode == TravelMode.FOOT) WALK_CHAIN_MAX_GAP_M else CAR_CHAIN_MAX_GAP_M
        return then.takeIf { gapM in 0.0..maxGapM }
    }

    private companion object {
        val WALK_ANNOUNCE_AT_M = listOf(150.0, 50.0, 15.0)
        const val CAR_CHAIN_MAX_GAP_M = 120.0
        const val WALK_CHAIN_MAX_GAP_M = 40.0
    }
}

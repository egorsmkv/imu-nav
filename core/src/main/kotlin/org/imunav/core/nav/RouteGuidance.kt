package org.imunav.core.nav

import org.imunav.core.route.ManeuverType
import org.imunav.core.route.Route
import org.imunav.core.route.RouteCursor
import org.imunav.core.route.TravelMode
import org.imunav.core.speed.MAX_SPEED_MPS
import org.imunav.core.speed.SpeedProfile
import kotlin.math.max
import kotlin.math.min

private const val MIN_ETA_SPEED_MPS = 1.0
private const val MIN_LEARNED_SAMPLES = 10

/** Derive all route-relative UI fields from one position, regardless of which estimator owns it. */
internal fun GuidanceState.withRouteProgress(
    car: RouteCursor,
    arriveM: Double,
    ready: Boolean,
    speedProfile: SpeedProfile? = null,
    mode: TravelMode = TravelMode.CAR,
): GuidanceState {
    val route = car.route
    val point = route.pointAt(car.s)
    val next = route.steps.indices.firstOrNull { route.steps[it].type != ManeuverType.DEPART && route.stepS(it) > car.s + 8.0 } ?: -1
    val remaining = (route.length - car.s).coerceAtLeast(0.0)
    return copy(
        active = true,
        route = route,
        s = car.s,
        position = point.point,
        bearingDeg = point.bearingDeg.toFloat(),
        nextStep = route.steps.getOrNull(next),
        nextStepIndex = next,
        distToNextM = if (next >= 0) route.stepS(next) - car.s else 0.0,
        thenStep = if (next >= 0) route.steps.getOrNull(next + 1) else null,
        remainingM = remaining,
        remainingS = remainingDurationS(route, car.s, speedProfile, mode),
        speedLimitKmh = route.maxspeedAtSegment(point.segment),
        arrived = ready && remaining < arriveM,
    )
}

/**
 * Estimate remaining travel time from [s] to the end of [route].
 *
 * Uses per-segment modeled speeds (adjusted by the driver's learned [speedProfile] once enough
 * samples exist) when available, otherwise sums per-step durations from the current step onward,
 * falling back to proportional total duration only when neither is present.
 */
internal fun remainingDurationS(route: Route, s: Double, speedProfile: SpeedProfile? = null, mode: TravelMode = TravelMode.CAR): Double {
    val clampedS = s.coerceIn(0.0, route.length)
    val remaining = route.length - clampedS
    if (remaining <= 0.0 || route.length <= 0.0) return 0.0
    segmentRemainingDurationS(route, clampedS, speedProfile, mode)?.let { return it }
    stepRemainingDurationS(route, clampedS)?.let { return it }
    return route.durationS * remaining / route.length
}

private fun segmentRemainingDurationS(route: Route, s: Double, speedProfile: SpeedProfile?, mode: TravelMode): Double? {
    val segmentCount = route.geometry.size - 1
    if (segmentCount <= 0 || route.segmentSpeedMps.size != segmentCount) return null
    val startSegment = route.segmentAt(s)
    var totalS = 0.0
    for (segment in startSegment until segmentCount) {
        val segStart = if (segment == startSegment) s else route.cumulative[segment]
        val segLength = (route.cumulative[segment + 1] - segStart).coerceAtLeast(0.0)
        if (segLength <= 0.0) continue
        val modelled = route.modelledSpeedAtSegment(segment) ?: return null
        val speed = effectiveEtaSpeedMps(route, segment, modelled, speedProfile, mode)
        totalS += segLength / speed
    }
    return totalS.takeIf { it.isFinite() && it >= 0.0 }
}

private fun effectiveEtaSpeedMps(route: Route, segment: Int, modelledMps: Double, speedProfile: SpeedProfile?, mode: TravelMode): Double {
    if (mode != TravelMode.CAR || speedProfile == null) return modelledMps.coerceIn(MIN_ETA_SPEED_MPS, MAX_SPEED_MPS)
    val limitKmh = route.maxspeedAtSegment(segment) ?: return modelledMps.coerceIn(MIN_ETA_SPEED_MPS, MAX_SPEED_MPS)
    val learnedSamples = if (limitKmh < 70) speedProfile.state.cityN else speedProfile.state.highwayN
    if (learnedSamples < MIN_LEARNED_SAMPLES) return modelledMps.coerceIn(MIN_ETA_SPEED_MPS, MAX_SPEED_MPS)
    val learnedMps = (limitKmh / 3.6) * speedProfile.ratioFor(limitKmh)
    return learnedMps.coerceIn(MIN_ETA_SPEED_MPS, MAX_SPEED_MPS)
}

private fun stepRemainingDurationS(route: Route, s: Double): Double? {
    if (route.steps.isEmpty()) return null
    val totalStepDuration = route.steps.sumOf { it.durationS.coerceAtLeast(0.0) }
    if (totalStepDuration <= 0.0) return null
    val current = route.steps.indices.lastOrNull { route.stepS(it) <= s } ?: 0
    val stepStartS = route.stepS(current)
    val stepEndS = if (current + 1 < route.steps.size) route.stepS(current + 1) else route.length
    val stepSpan = (stepEndS - stepStartS).coerceAtLeast(0.0)
    val currentRemaining = if (stepSpan > 0.0) {
        route.steps[current].durationS.coerceAtLeast(0.0) * ((stepEndS - s).coerceIn(0.0, stepSpan) / stepSpan)
    } else {
        0.0
    }
    var tail = 0.0
    for (index in current + 1 until route.steps.size) tail += route.steps[index].durationS.coerceAtLeast(0.0)
    return (currentRemaining + tail).takeIf { it.isFinite() && it >= 0.0 }
}

/** Legacy Kotlin drift display; native mode supplies its covariance-plus-systematic safety radius instead. */
internal fun kotlinUncertainty(source: PositionSource, cellAccuracyM: Double, gpsUsed: Boolean, startAccuracyM: Double, netFresh: Boolean, driftM: Double): Double = when {
    source.isGps -> 15.0

    source == PositionSource.CELL -> cellAccuracyM

    else -> {
        val anchor = if (gpsUsed) 25.0 else max(25.0, startAccuracyM)
        val cap = max(if (netFresh) 350.0 else 600.0, anchor)
        max(30.0, min(cap, anchor + driftM))
    }
}

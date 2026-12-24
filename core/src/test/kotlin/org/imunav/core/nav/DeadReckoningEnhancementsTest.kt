package org.imunav.core.nav

import org.imunav.core.Tuning
import org.imunav.core.geo.GeoPoint
import org.imunav.core.geo.LocalProjection
import org.imunav.core.gnss.FixSource
import org.imunav.core.gnss.GpsState
import org.imunav.core.gnss.JudgedFix
import org.imunav.core.gnss.PositioningSnapshot
import org.imunav.core.gnss.RawFix
import org.imunav.core.gnss.Verdict
import org.imunav.core.imu.ImuSample
import org.imunav.core.imu.TurnEvidence
import org.imunav.core.route.ManeuverModifier
import org.imunav.core.route.ManeuverType
import org.imunav.core.route.Route
import org.imunav.core.route.Step
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers gyro turn-match ambiguity guarding, drift tightening on snaps, and native Kalman parity. */
class DeadReckoningEnhancementsTest {
    private val proj = LocalProjection(GeoPoint(50.45, 30.52))
    private val empty = PositioningSnapshot(null, null, null, null, GpsState.LOST, false, null)

    @Test
    fun ambiguousGridTurnsDoNotTriggerFalseGyroSnap() {
        // Two identical 90° right turns separated by 180 m, both well inside the [-400, +300] m search window.
        val points = buildList {
            for (y in 0..400 step 20) add(proj.toGeo(0.0, y.toDouble()))
            for (x in 20..180 step 20) add(proj.toGeo(x.toDouble(), 400.0))
            for (y in 380 downTo 0 step 20) add(proj.toGeo(180.0, y.toDouble()))
        }
        val firstTurnIdx = 20 // s = 400 m
        val secondTurnIdx = 29 // s = 580 m
        val route = Route(
            points,
            listOf(
                Step(ManeuverType.DEPART, null, "North", 400.0, 40.0, 0),
                Step(ManeuverType.TURN, ManeuverModifier.RIGHT, "Cross", 180.0, 18.0, firstTurnIdx),
                Step(ManeuverType.TURN, ManeuverModifier.RIGHT, "South", 400.0, 40.0, secondTurnIdx),
                Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, points.lastIndex),
            ),
            98.0,
            maxspeedKmh = List(points.size - 1) { 50 },
        )
        val logs = mutableListOf<String>()
        val engine = NavigationEngine(
            tuning = { Tuning(turnHoldEnabled = false) },
            listener = object : NavListener {
                override fun onLog(message: String) {
                    logs += message
                }
            },
        )
        engine.start(route, points.last(), nowMs = 0)
        // Place marker at s = 300 m so both 90° right turns (~400 m and ~580 m) are unconsumed and within +300 m.
        engine.resumeAt(300.0)
        // Feed a 90° right gyro turn over 3 seconds while moving.
        var t = 20L
        while (t <= 3000L) {
            engine.onImu(ImuSample(t, null, 30f, floatArrayOf(1.2f, 0f, 0f), floatArrayOf(0.5f, 0f, 0f)))
            t += 20
        }
        engine.tick(3000L, empty)
        assertTrue(logs.any { it.startsWith("turn_match_ambiguous") }, "expected ambiguity guard: $logs")
        assertTrue(logs.none { it.startsWith("turn_snap") }, "must abstain on ambiguous grid turns: $logs")
    }

    @Test
    fun nativeKalmanReceivesTerrainEvidenceAndJamRecoveryAndDetectsBlindUturn() {
        fun heightAt(y: Double) = 150.0 + 15.0 * sin(2 * PI * y / 700.0) + 6.0 * sin(2 * PI * y / 230.0)
        val pts = (0..3000 step 20).map { proj.toGeo(0.0, it.toDouble()) }
        val heights = DoubleArray(pts.size) { heightAt(it * 20.0) }
        val route = Route(
            pts,
            listOf(
                Step(ManeuverType.DEPART, null, "Hill Rd", 3000.0, 200.0, 0),
                Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, pts.lastIndex),
            ),
            200.0,
            elevationM = heights,
        )

        val receivedTerrain = mutableListOf<TerrainEvidence>()
        val recoveryFlags = mutableListOf<Boolean>()
        val alerts = mutableListOf<NavAlert>()
        val logs = mutableListOf<String>()

        var nativeS = 0.0
        val provider = object : RouteEstimateProvider {
            override fun estimate(nowMs: Long, positioning: PositioningSnapshot, motion: MotionEvidence?, turn: TurnEvidence?): RouteEstimate =
                error("should call extended estimate overload")

            override fun estimate(
                nowMs: Long,
                positioning: PositioningSnapshot,
                motion: MotionEvidence?,
                turn: TurnEvidence?,
                terrain: TerrainEvidence?,
                jamRecovering: Boolean,
            ): RouteEstimate {
                terrain?.let { receivedTerrain += it }
                recoveryFlags += jamRecovering
                return RouteEstimate(nativeS, 15.0, 120.0, positioning.lastUsableGps != null)
            }
        }

        val engine = NavigationEngine(
            listener = object : NavListener {
                override fun onAlert(alert: NavAlert) {
                    alerts += alert
                }

                override fun onLog(message: String) {
                    logs += message
                }
            },
            nativeEstimator = provider,
        )
        engine.start(route, pts.last(), nowMs = 0, estimator = NavigationEstimator.NATIVE_KALMAN)

        // Seed trusted point via one GOOD GPS fix while jammed=true so jam recovery activates when jammed clears.
        val startFix = RawFix(FixSource.GPS, 1_000, 1_000, pts[0].lat, pts[0].lon, accuracyM = 5f, speedMps = 15f)
        engine.tick(1_000, empty.copy(lastUsableGps = JudgedFix(startFix, Verdict.GOOD), gpsState = GpsState.OK, jammed = true))
        assertFalse(recoveryFlags.last())

        // Jamming clears + GPS lost -> jam recovery becomes active and barometer climbs along hills.
        var t = 1_000L
        var d = 15.0
        while (t < 80_000L) {
            repeat(5) {
                t += 100
                d += 1.5
                val hPa = 1013.25 * (1.0 - heightAt(d) / 44_330.0).pow(5.255)
                engine.onPressure(hPa, t)
            }
            nativeS = d
            engine.tick(t, empty.copy(jammed = false))
        }
        assertTrue(recoveryFlags.any { it }, "jam recovery must reach native estimator")
        assertTrue(receivedTerrain.isNotEmpty(), "confident barometer terrain match must reach native estimator")

        // Feed a 150° U-turn on straight road while blind -> native mode offers blind deviation.
        val uturnStart = t
        while (t < uturnStart + 3000L) {
            t += 20
            engine.onImu(ImuSample(t, null, 55f, floatArrayOf(1.2f, 0f, 0f), floatArrayOf(0.8f, 0f, 0f)))
        }
        engine.tick(t, empty)
        assertTrue(engine.state.blindDeviation, "native mode should offer blind U-turn deviation: $logs")
        assertTrue(NavAlert.OFF_ROUTE in alerts)
        assertEquals(1, logs.count { it.startsWith("blind_deviation ") })
    }
}

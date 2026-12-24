package org.imunav.core.nav

import org.imunav.core.geo.GeoPoint
import org.imunav.core.geo.LocalProjection
import org.imunav.core.route.ManeuverModifier
import org.imunav.core.route.ManeuverType
import org.imunav.core.route.Route
import org.imunav.core.route.RouteCursor
import org.imunav.core.route.Step
import org.imunav.core.route.TravelMode
import org.imunav.core.speed.SpeedProfile
import org.imunav.core.speed.SpeedProfileStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers segment/step-aware ETA, speed-aware maneuver timing, and chained voice prompts. */
class RouteGuidanceEnhancementsTest {
    private val proj = LocalProjection(GeoPoint(50.45, 30.52))

    @Test
    fun remainingDurationUsesSegmentSpeedsInsteadOfFlatDistanceRatio() {
        // 1000 m city at 10 m/s (100 s) + 1000 m highway at 25 m/s (40 s) = 140 s total.
        val points = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 1000.0), proj.toGeo(0.0, 2000.0))
        val steps = listOf(
            Step(ManeuverType.DEPART, null, "City", 1000.0, 100.0, 0),
            Step(ManeuverType.TURN, ManeuverModifier.RIGHT, "Highway", 1000.0, 40.0, 1),
            Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, 2),
        )
        val route = Route(
            geometry = points,
            steps = steps,
            durationS = 140.0,
            maxspeedKmh = listOf(50, 110),
            segmentSpeedMps = listOf(10.0, 25.0),
        )
        val seg0 = route.cumulative[1]
        val seg1 = route.cumulative[2] - route.cumulative[1]
        assertEquals(seg0 / 10.0 + seg1 / 25.0, remainingDurationS(route, 0.0), 1e-6)
        // Halfway in distance (at step 1) only the fast highway segment remains, not half the total duration.
        assertEquals(seg1 / 25.0, remainingDurationS(route, route.stepS(1)), 1e-6)
        assertEquals(seg1 / 50.0, remainingDurationS(route, route.stepS(1) + seg1 / 2.0), 1e-6)
        assertEquals(0.0, remainingDurationS(route, route.length), 1e-6)
    }

    @Test
    fun remainingDurationFallsBackToStepDurationsWhenSegmentSpeedsAreAbsent() {
        val points = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 1000.0), proj.toGeo(0.0, 2000.0))
        val steps = listOf(
            Step(ManeuverType.DEPART, null, "Slow", 1000.0, 120.0, 0),
            Step(ManeuverType.TURN, ManeuverModifier.RIGHT, "Fast", 1000.0, 30.0, 1),
            Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, 2),
        )
        val route = Route(points, steps, 150.0)
        assertEquals(90.0, remainingDurationS(route, route.stepS(1) / 2.0), 1e-6)
        assertEquals(30.0, remainingDurationS(route, route.stepS(1)), 1e-6)
    }

    @Test
    fun learnedSpeedProfileAdaptsCarEtaOnceEnoughSamplesExist() {
        val points = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 1000.0))
        val route = Route(
            geometry = points,
            steps = listOf(Step(ManeuverType.DEPART, null, "City", 1000.0, 72.0, 0), Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, 1)),
            durationS = 72.0,
            maxspeedKmh = listOf(50),
            segmentSpeedMps = listOf(50.0 / 3.6),
        )
        val isolatedStore = object : SpeedProfileStore {
            private var saved = SpeedProfile.State()
            override fun load() = saved
            override fun save(state: SpeedProfile.State) {
                saved = state
            }
        }
        val profile = SpeedProfile(isolatedStore)
        val expectedBaseline = route.length / (50.0 / 3.6)
        // Before 10 samples, keep modeled router duration.
        repeat(5) { profile.learn(10.0, 50) }
        assertEquals(expectedBaseline, remainingDurationS(route, 0.0, profile, TravelMode.CAR), 1e-6)
        // After 25 samples at 10 m/s (36 km/h on a 50 km/h road), ETA reflects the slower pace (~100 s).
        repeat(20) { profile.learn(10.0, 50) }
        val adapted = remainingDurationS(route, 0.0, profile, TravelMode.CAR)
        assertTrue(adapted > expectedBaseline + 15.0, "expected slower learned ETA, got $adapted vs $expectedBaseline")
        // Walking mode never applies car SpeedProfile.
        assertEquals(expectedBaseline, remainingDurationS(route, 0.0, profile, TravelMode.FOOT), 1e-6)
    }

    @Test
    fun highwaySpeedAnnouncesTurnEarlierThanCitySpeed() {
        val points = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 1000.0), proj.toGeo(500.0, 1000.0))
        val route = Route(
            points,
            listOf(
                Step(ManeuverType.DEPART, null, "M06", 1000.0, 40.0, 0),
                Step(ManeuverType.OFF_RAMP, ManeuverModifier.RIGHT, "Exit 4", 500.0, 30.0, 1),
                Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, 2),
            ),
            70.0,
        )
        val spokenCity = mutableListOf<String>()
        val alertsCity = mutableListOf<NavAlert>()
        val cityAnnouncer = GuidanceAnnouncer(
            object : NavListener {
                override fun onAlert(alert: NavAlert) {
                    alertsCity += alert
                }
            },
        ) { text, _ -> spokenCity += text }

        val spokenHighway = mutableListOf<String>()
        val alertsHighway = mutableListOf<NavAlert>()
        val highwayAnnouncer = GuidanceAnnouncer(
            object : NavListener {
                override fun onAlert(alert: NavAlert) {
                    alertsHighway += alert
                }
            },
        ) { text, _ -> spokenHighway += text }

        val cursor = RouteCursor(route).also { it.moveTo(910.0) } // 90 m before exit
        val state = GuidanceState().withRouteProgress(cursor, arriveM = 30.0, ready = true)
        cityAnnouncer.announce(state, EnglishPhrases, speedMps = 10.0, gpsUsed = true)
        highwayAnnouncer.announce(state, EnglishPhrases, speedMps = 30.0, gpsUsed = true)

        assertTrue(NavAlert.TURN_SOON in alertsCity && NavAlert.TURN_NOW !in alertsCity)
        assertTrue(NavAlert.TURN_NOW in alertsHighway, "at 108 km/h, 90 m (~3 s) should trigger TURN_NOW")
        assertTrue(spokenHighway.last().startsWith("Take the ramp right"), spokenHighway.toString())
    }

    @Test
    fun closeFollowingManeuverIsChainedInAllLanguages() {
        val points = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 300.0), proj.toGeo(80.0, 300.0), proj.toGeo(80.0, 500.0))
        val route = Route(
            points,
            listOf(
                Step(ManeuverType.DEPART, null, "Main", 300.0, 30.0, 0),
                Step(ManeuverType.TURN, ManeuverModifier.RIGHT, "Short St", 80.0, 10.0, 1),
                Step(ManeuverType.TURN, ManeuverModifier.LEFT, "Next Ave", 200.0, 20.0, 2),
                Step(ManeuverType.ARRIVE, null, "", 0.0, 0.0, 3),
            ),
            60.0,
        )
        val cursor = RouteCursor(route).also { it.moveTo(270.0) } // 30 m before first turn; second turn is 80 m later
        val state = GuidanceState().withRouteProgress(cursor, arriveM = 30.0, ready = true)

        for ((phrases, connector) in listOf(EnglishPhrases to ", then ", UkrainianPhrases to ", а потім ", RussianPhrases to ", а затем ")) {
            val spoken = mutableListOf<String>()
            val announcer = GuidanceAnnouncer(object : NavListener {}) { text, _ -> spoken += text }
            announcer.announce(state, phrases, speedMps = 10.0, gpsUsed = true)
            assertEquals(1, spoken.size)
            assertTrue(spoken.single().contains(connector), "expected chained maneuver for $phrases: $spoken")
        }

        // Far-away second turn (> 120 m) is not chained.
        val farPoints = listOf(proj.toGeo(0.0, 0.0), proj.toGeo(0.0, 300.0), proj.toGeo(250.0, 300.0), proj.toGeo(250.0, 500.0))
        val farRoute = Route(farPoints, route.steps, 80.0)
        val farCursor = RouteCursor(farRoute).also { it.moveTo(270.0) }
        val farState = GuidanceState().withRouteProgress(farCursor, arriveM = 30.0, ready = true)
        val farSpoken = mutableListOf<String>()
        GuidanceAnnouncer(object : NavListener {}) { text, _ -> farSpoken += text }.announce(farState, EnglishPhrases, speedMps = 10.0, gpsUsed = true)
        assertFalse(farSpoken.single().contains(", then "), farSpoken.toString())
    }
}

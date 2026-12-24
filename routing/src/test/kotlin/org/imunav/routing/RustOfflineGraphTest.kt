package org.imunav.routing

import org.imunav.core.geo.GeoPoint
import org.imunav.core.route.HazardKind
import org.imunav.core.route.ManeuverModifier
import org.imunav.core.route.ManeuverType
import org.imunav.core.route.RoadPreference
import org.imunav.core.route.TravelMode
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Exercises the shipped JNI loader, importer and Route adapter together on a public synthetic network. */
class RustOfflineGraphTest {
    private val osm = """
        <osm version="0.6">
        <node id="1" lat="50.45" lon="30.5"/><node id="2" lat="50.46" lon="30.5"/>
        <node id="3" lat="50.46" lon="30.51"/><node id="4" lat="50.47" lon="30.5"/>
        <way id="1"><nd ref="1"/><nd ref="2"/><nd ref="4"/><tag k="highway" v="primary"/><tag k="name" v="Northway"/><tag k="maxspeed" v="50"/></way>
        <way id="2"><nd ref="2"/><nd ref="3"/><tag k="highway" v="secondary"/><tag k="name" v="Eastway"/><tag k="maxspeed" v="30"/></way>
        </osm>
    """.trimIndent()

    @Test
    fun rustImportAndNativeRoutePreserveTheAppContract() {
        val temporary = createTempDirectory().toFile()
        try {
            val input = File(temporary, "test.osm").also { it.writeText(osm) }
            val pack = File(temporary, "pack")
            val info = buildGraph(input, pack, "Test", minNetworkSize = 0, withSearch = false)
            assertEquals(PackInfo.FORMAT, info.routingFormat)
            assertTrue(File(pack, "shared.routing").isFile)
            OfflineGraph.load(pack).use { graph ->
                val points = listOf(GeoPoint(50.4502, 30.5001), GeoPoint(50.4601, 30.5099))
                val route = graph.route(points)
                assertTrue("car_balanced" in graph.profiles)
                assertEquals(route.geometry, graph.route(points, preference = RoadPreference.BALANCED).geometry)
                assertTrue(route.length in 1700.0..1900.0)
                assertTrue(route.steps.any { it.type == ManeuverType.TURN && it.modifier == ManeuverModifier.RIGHT && it.name == "Eastway" })
                assertEquals(ManeuverType.DEPART, route.steps.first().type)
                assertEquals(ManeuverType.ARRIVE, route.steps.last().type)
                assertEquals(route.geometry.size - 1, route.segmentSpeedMps.size)
                assertTrue(route.maxspeedKmh.containsAll(listOf(50, 30)))
                assertTrue(graph.route(points, TravelMode.FOOT).durationS > route.durationS)
                // The JNI path without the full scan answers identically.
                OfflineGraph.load(pack, validate = false).use { trusted -> assertEquals(route.geometry, trusted.route(points).geometry) }
                RoutingRequest().use { request ->
                    request.cancel()
                    assertFailsWith<CancellationException> { graph.route(points, request = request) }
                }
                val matched = graph.mapMatch(listOf(points.first(), GeoPoint(50.4599, 30.5001), points.last()))
                assertTrue(matched.lengthM in 1700.0..1900.0)
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    @Test
    fun singleModePacksEnableOnlyTheirDeclaredMode() {
        val temporary = createTempDirectory().toFile()
        try {
            val input = File(temporary, "test.osm").also { it.writeText(osm) }
            val combined = File(temporary, "combined")
            val info = buildGraph(input, combined, "Test", minNetworkSize = 0, withSearch = false)
            for (mode in TravelMode.entries) {
                val selected = File(temporary, mode.profile)
                combined.copyRecursively(selected)
                val other = if (mode == TravelMode.CAR) TravelMode.FOOT else TravelMode.CAR
                assertTrue(File(selected, "${other.profile}.routing").delete())
                if (mode == TravelMode.FOOT) assertTrue(File(selected, "car_balanced.routing").delete())
                val size = selected.walkTopDown().filter { it.isFile && it.name != PackInfo.FILE }.sumOf { it.length() }
                File(selected, PackInfo.FILE).writeText(
                    info.copy(
                        profiles = if (mode ==
                            TravelMode.CAR
                        ) {
                            listOf("car", "car_balanced")
                        } else {
                            listOf("foot")
                        },
                        sizeBytes = size,
                    ).toJson(),
                )
                OfflineGraph.load(selected).use { graph ->
                    assertTrue(graph.supports(mode))
                    assertTrue(!graph.supports(other))
                    val points = listOf(GeoPoint(50.4502, 30.5001), GeoPoint(50.4601, 30.5099))
                    assertTrue(graph.route(points, mode).length > 0)
                    assertFailsWith<OfflineRoutingException> { graph.route(points, other) }
                }
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    @Test
    fun oldPacksAreRejectedBeforeOpeningNativeFiles() {
        val temporary = createTempDirectory().toFile()
        try {
            for (format in listOf(null, "rust-ch-1", "rust-ch-2", "rust-ch-3")) {
                File(temporary, PackInfo.FILE).writeText(PackInfo("old", "", "", doubleArrayOf(50.0, 51.0, 30.0, 31.0), 0, routingFormat = format).toJson())
                assertFailsWith<OfflineRoutingException> { OfflineGraph.load(temporary) }
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    @Test
    fun offlineRoutesExposeTrafficSignalsAndTrafficCalmingForHazards() {
        val hazardOsm = """
            <osm version="0.6">
            <node id="1" lat="50.450" lon="30.500"/>
            <node id="2" lat="50.455" lon="30.500"><tag k="traffic_calming" v="bump"/></node>
            <node id="3" lat="50.460" lon="30.500"><tag k="highway" v="traffic_signals"/></node>
            <node id="4" lat="50.470" lon="30.500"/>
            <way id="1"><nd ref="1"/><nd ref="2"/><nd ref="3"/><nd ref="4"/><tag k="highway" v="primary"/><tag k="name" v="Signal Ave"/></way>
            </osm>
        """.trimIndent()
        val temporary = createTempDirectory().toFile()
        try {
            val input = File(temporary, "hazards.osm").also { it.writeText(hazardOsm) }
            val pack = File(temporary, "pack")
            buildGraph(input, pack, "Hazards", minNetworkSize = 0, withSearch = false)
            OfflineGraph.load(pack).use { graph ->
                val route = graph.route(listOf(GeoPoint(50.4505, 30.500), GeoPoint(50.4695, 30.500)))
                assertEquals(1, route.signals.size)
                assertEquals(1, route.trafficCalming.size)
                val kinds = route.hazards().map { it.kind }
                assertTrue(HazardKind.TRAFFIC_SIGNAL in kinds)
                assertTrue(HazardKind.TRAFFIC_CALMING in kinds)
            }
        } finally {
            temporary.deleteRecursively()
        }
    }
}

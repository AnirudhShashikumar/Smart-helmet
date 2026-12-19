package com.example.smarthelmet.navigation

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class NavigationTest {
    private val a = Coordinate(12.0, 77.0)
    private val b = Coordinate(12.001, 77.0)
    private val c = Coordinate(12.001, 77.001)
    private val d = Coordinate(12.002, 77.001)
    private val destination = Destination("Test destination", "", d)
    private val ab = a.distanceTo(b)
    private val bc = b.distanceTo(c)
    private val cd = c.distanceTo(d)
    private val route = NavigationRoute(
        listOf(a, b, c, d), ab + bc + cd, 65.0,
        listOf(
            Maneuver(Direction.STRAIGHT, "Head north", 0.0, 0.0),
            Maneuver(Direction.RIGHT, "Turn right", ab, 20.0),
            Maneuver(Direction.LEFT, "Turn left", ab + bc, 45.0),
            Maneuver(Direction.ARRIVAL, "Arrive", ab + bc + cd, 65.0)
        )
    )

    private fun fix(point: Coordinate, time: Long, speed: Float = 8f, bearing: Float? = null, accuracy: Float = 5f) =
        Fix(point, accuracy, speed, bearing, time)

    @Test fun coordinatesRejectInvalidValuesAndPreservePrecision() {
        assertEquals(Coordinate(13.129421, 77.586012), Coordinate.parse("13.129421, 77.586012"))
        listOf("91,77", "12,181", "12,NaN", "Infinity,77", "1,2,3", "Bengaluru").forEach {
            assertNull(Coordinate.parse(it))
        }
        assertEquals(111.2, ab, 0.3)
        assertEquals(222.4, Coordinate(0.0, 179.999).distanceTo(Coordinate(0.0, -179.999)), 0.4)
    }

    @Test fun fixFreshnessUsesElapsedTimeAndAccuracy() {
        assertTrue(fix(a, 1_000).usable(9_000))
        assertFalse(fix(a, 1_000).usable(9_001))
        assertFalse(fix(a, 10_000).usable(9_000))
        assertFalse(fix(a, 1_000, accuracy = 50f).usable(1_100))
    }

    @Test fun guidanceAdvancesByRouteDistanceThroughTurns() {
        val tracker = RouteProgressTracker(route)
        val first = tracker.update(fix(a, 1_000, bearing = 0f), 10_000).progress!!
        assertEquals(Direction.RIGHT, first.next.direction)
        assertEquals(ab, first.nextDistance, 0.5)
        tracker.update(fix(Coordinate(12.0005, 77.0), 8_000, bearing = 0f), 17_000)
        val beforeTurn = tracker.update(fix(Coordinate(12.0009, 77.0), 14_000, bearing = 0f), 23_000).progress!!
        assertEquals(Direction.RIGHT, beforeTurn.next.direction)
        assertTrue(beforeTurn.nextDistance < 13)
        val afterTurn = tracker.update(fix(Coordinate(12.001, 77.00025), 19_000, bearing = 90f), 28_000).progress!!
        assertEquals(Direction.LEFT, afterTurn.next.direction)
        assertTrue(afterTurn.remaining < first.remaining)
        assertTrue(afterTurn.seconds < first.seconds)
    }

    @Test fun stationaryJitterDoesNotAdvanceManeuverOrReroute() {
        val tracker = RouteProgressTracker(route)
        tracker.update(fix(a, 1_000, 0f), 0)
        repeat(8) { index ->
            val update = tracker.update(fix(Coordinate(12.00004, 77.00006), 2_000L + index * 1_000, 0f), 0)
            assertEquals(0.0, update.progress!!.traveled, 0.1)
            assertFalse(update.shouldReroute)
            assertFalse(update.arrived)
        }
    }

    @Test fun wrongTurnNeedsMultipleAccurateMovingObservations() {
        val tracker = RouteProgressTracker(route)
        tracker.update(fix(a, 1_000), 0)
        assertFalse(tracker.update(fix(Coordinate(12.0, 77.0005), 10_000), 0).shouldReroute)
        assertFalse(tracker.update(fix(Coordinate(12.0, 77.0006), 12_000), 0).shouldReroute)
        assertTrue(tracker.update(fix(Coordinate(12.0, 77.0008), 14_000), 0).shouldReroute)
    }

    @Test fun arrivalRequiresProgressAndTwoAccurateEndFixes() {
        val tracker = RouteProgressTracker(route)
        assertFalse(tracker.update(fix(d, 1_000), 0).arrived)
        val onRoute = RouteProgressTracker(route)
        listOf(a, Coordinate(12.0005, 77.0), b, Coordinate(12.001, 77.0005),
            c, Coordinate(12.0015, 77.001)).forEachIndexed { index, point ->
            assertFalse(onRoute.update(fix(point, 1_000L + index * 8_000), 0).arrived)
        }
        assertFalse(onRoute.update(fix(d, 49_000, accuracy = 28f), 0).arrived)
        assertFalse(onRoute.update(fix(d, 51_000), 0).arrived)
        assertTrue(onRoute.update(fix(d, 52_000), 0).arrived)
    }

    @Test fun voiceAnnouncesEachStageOnceAndUsesSupportedManeuverDetails() {
        val voice = AnnouncementScheduler()
        val turn = route.maneuvers[1]
        fun at(distance: Double) = Progress(0, 0.0, turn, distance, null, 600.0, 50.0, 0L, true)
        assertNotNull(voice.prompt(at(200.0), 15f))
        assertNull(voice.prompt(at(220.0), 15f))
        assertNotNull(voice.prompt(at(80.0), 15f))
        assertEquals("Turn right", voice.prompt(at(15.0), 15f))
        assertNull(voice.prompt(at(12.0), 15f))
        assertEquals("At the roundabout, take exit 3 onto Airport Road",
            formatManeuver("roundabout", "", "Airport Road", 3, 20).second)
        assertEquals("Take the exit on the left", formatManeuver("off ramp", "slight left", "", 0, -1).second)
        assertEquals("Arrive at your destination", formatManeuver("arrive", "", "", 0, -1).second)
    }

    @Test fun rerouteBackoffIsBounded() {
        val backoff = RerouteBackoff()
        assertTrue(backoff.begin(0))
        assertFalse(backoff.begin(10_000))
        backoff.failed(10_000)
        assertFalse(backoff.begin(24_999))
        assertTrue(backoff.begin(25_000))
        backoff.failed(26_000)
        assertFalse(backoff.begin(55_999))
        assertTrue(backoff.begin(56_000))
        backoff.accepted()
        assertFalse(backoff.begin(60_000))
        assertTrue(backoff.begin(71_000))
    }

    @Test fun sessionWaitsForFixPreviewsStartsAndCanEndIndependently() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            var now = 1_000L
            val session = NavigationSession(scope, object : RoutingProvider {
                override suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean) = listOf(route)
            }, { now }, { 0L }, {}, {})
            assertNull(session.startProblem(null)) // Free ride has no navigation requirements.
            assertFalse(session.start())
            session.plan(destination, null)
            assertTrue(session.state.value is NavigationState.WaitingForFix)
            session.onFix(fix(a, now))
            withTimeout(3_000) { session.state.first { it is NavigationState.Preview } }
            assertNull(session.startProblem(fix(a, now)))
            assertTrue(session.start())
            session.onFix(fix(a, now))
            assertEquals(NavigationState.Status.GUIDING, (session.state.value as NavigationState.Active).status)
            now += 9_000
            session.checkLocation(fix(a, 1_000))
            assertEquals(NavigationState.Status.LOCATING, (session.state.value as NavigationState.Active).status)
            session.end()
            assertEquals(NavigationState.Idle, session.state.value)
        } finally { scope.cancel() }
    }

    @Test fun confirmedWrongTurnReplacesRouteAndPreservesDestination() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val replacement = NavigationRoute(route.geometry, route.distance, route.duration, route.maneuvers)
            val spoken = mutableListOf<String>()
            var requests = 0
            var now = 1_000L
            val session = NavigationSession(scope, object : RoutingProvider {
                override suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean): List<NavigationRoute> {
                    requests++
                    return listOf(if (alternatives) route else replacement)
                }
            }, { now }, { 0 }, { spoken.add(it) }, {})
            session.plan(destination, fix(a, now))
            withTimeout(3_000) { session.state.first { it is NavigationState.Preview } }
            session.start()
            session.onFix(fix(a, now))
            listOf(77.0005, 77.0006, 77.0008).forEach { lon ->
                now += 2_000
                session.onFix(fix(Coordinate(12.0, lon), now, bearing = 90f))
            }
            val next = withTimeout(3_000) { session.state.first { it.plan()?.route === replacement } }
            assertEquals(destination, next.destination())
            assertEquals(2, requests)
            assertEquals(1, spoken.count { it == "Recalculating route." })
        } finally { scope.cancel() }
    }

    @Test fun failedProviderLeavesAnExplicitRetryableState() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val session = NavigationSession(scope, object : RoutingProvider {
                override suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean): List<NavigationRoute> {
                    throw IOException("Provider is busy. Try again shortly.")
                }
            }, { 1_000 }, { 0 }, {}, {})
            session.plan(destination, fix(a, 1_000))
            val error = withTimeout(3_000) { session.state.first { it is NavigationState.PlanError } }
            assertEquals(destination, error.destination())
            assertFalse(session.start())
        } finally { scope.cancel() }
    }
}

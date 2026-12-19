package com.example.smarthelmet

import com.example.smarthelmet.geofence.GeoPoint
import com.example.smarthelmet.geofence.GeofenceInsideStatus
import com.example.smarthelmet.geofence.GeofencePolygonUtils
import com.example.smarthelmet.geofence.GeofenceTransitionEvent
import com.example.smarthelmet.geofence.GeofenceTransitionTracker
import com.example.smarthelmet.geofence.PolygonValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofencePolygonUtilsTest {

    // Roughly 1.1 km x 1.1 km square centered near Bangalore.
    private val sampleSquare = listOf(
        GeoPoint(12.970, 77.590),
        GeoPoint(12.970, 77.600),
        GeoPoint(12.980, 77.600),
        GeoPoint(12.980, 77.590)
    )

    // Concave L-shaped polygon (top-right quadrant is cut out).
    private val concaveLShape = listOf(
        GeoPoint(12.970, 77.590),
        GeoPoint(12.970, 77.600),
        GeoPoint(12.975, 77.600),
        GeoPoint(12.975, 77.595),
        GeoPoint(12.980, 77.595),
        GeoPoint(12.980, 77.590)
    )

    // Self-intersecting bowtie / figure-8.
    private val bowtie = listOf(
        GeoPoint(12.970, 77.590),
        GeoPoint(12.980, 77.600),
        GeoPoint(12.970, 77.600),
        GeoPoint(12.980, 77.590)
    )

    @Test
    fun validatePolygon_acceptsValidSquareAndClosesRing() {
        val result = GeofencePolygonUtils.validatePolygon(sampleSquare)
        assertTrue(result is PolygonValidationResult.Valid)
        val valid = result as PolygonValidationResult.Valid
        assertEquals(4, valid.distinctVertexCount)
        assertEquals(valid.closedPolygon.first(), valid.closedPolygon.last())
        assertTrue(valid.areaSquareMeters > 500_000.0)
    }

    @Test
    fun validatePolygon_rejectsTooFewPoints() {
        val result = GeofencePolygonUtils.validatePolygon(sampleSquare.take(2))
        assertTrue(result is PolygonValidationResult.Invalid)
    }

    @Test
    fun validatePolygon_rejectsTinyArea() {
        val tiny = listOf(
            GeoPoint(12.97000, 77.59000),
            GeoPoint(12.97000, 77.59002),
            GeoPoint(12.97002, 77.59002)
        )
        val result = GeofencePolygonUtils.validatePolygon(tiny)
        assertTrue(result is PolygonValidationResult.Invalid)
    }

    @Test
    fun validatePolygon_rejectsSelfIntersectingBowtie() {
        val result = GeofencePolygonUtils.validatePolygon(bowtie)
        assertTrue(result is PolygonValidationResult.Invalid)
    }

    @Test
    fun validatePolygon_acceptsConcaveLShape() {
        val result = GeofencePolygonUtils.validatePolygon(concaveLShape)
        assertTrue(result is PolygonValidationResult.Valid)
    }

    @Test
    fun isPointInsidePolygon_squareInsideOutsideAndEdge() {
        val closed = GeofencePolygonUtils.closePolygon(sampleSquare)
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.975, 77.595), closed))
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.985, 77.595), closed))
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.975, 77.605), closed))
        // Directly on bottom edge and corner vertex.
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.970, 77.595), closed))
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.970, 77.590), closed))
    }

    @Test
    fun isPointInsidePolygon_handlesConcaveCutoutAccurately() {
        val closed = GeofencePolygonUtils.closePolygon(concaveLShape)
        // Inside lower arm
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.972, 77.598), closed))
        // Inside vertical arm
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.978, 77.592), closed))
        // Inside cut-out top-right notch -> MUST be outside!
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.978, 77.598), closed))
    }

    @Test
    fun representativePoints_areValidInsideAndOutside() {
        val inside = GeofencePolygonUtils.findRepresentativeInsidePoint(concaveLShape)
        val outside = GeofencePolygonUtils.findRepresentativeOutsidePoint(concaveLShape)
        assertNotNull(inside)
        assertNotNull(outside)
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(inside!!, concaveLShape))
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(outside!!, concaveLShape))
    }

    @Test
    fun transitionTracker_requiresConsecutiveAccurateFixesAndDoesNotSpamExit() {
        val closed = GeofencePolygonUtils.closePolygon(sampleSquare)
        val inside = GeoPoint(12.975, 77.595)
        val outside = GeoPoint(12.990, 77.595)

        val tracker = GeofenceTransitionTracker(
            maxAcceptableAccuracyMeters = 35f,
            requiredConsecutiveSamples = 2
        )

        // Establish initial INSIDE status (2 accurate fixes).
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(inside, closed, 10f))
        assertEquals(GeofenceTransitionEvent.ENTERED_INITIAL, tracker.evaluate(inside, closed, 10f))
        assertEquals(GeofenceInsideStatus.INSIDE, tracker.currentStatus)

        // Inaccurate outside spike MUST be ignored.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 80f))
        assertEquals(GeofenceInsideStatus.INSIDE, tracker.currentStatus)

        // Single accurate outside reading waits for confirmation.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 10f))
        assertEquals(GeofenceInsideStatus.INSIDE, tracker.currentStatus)

        // Second consecutive accurate outside reading triggers EXITED.
        assertEquals(GeofenceTransitionEvent.EXITED, tracker.evaluate(outside, closed, 10f))
        assertEquals(GeofenceInsideStatus.OUTSIDE, tracker.currentStatus)

        // Subsequent outside readings must NOT re-fire exit alerts.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 8f))
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 8f))

        // Return inside (2 consecutive accurate fixes) re-arms exit alerts.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(inside, closed, 10f))
        assertEquals(GeofenceTransitionEvent.RETURNED_INSIDE, tracker.evaluate(inside, closed, 10f))
        assertEquals(GeofenceInsideStatus.INSIDE, tracker.currentStatus)

        // Second exit triggers EXITED again!
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 10f))
        assertEquals(GeofenceTransitionEvent.EXITED, tracker.evaluate(outside, closed, 10f))
    }

    @Test
    fun transitionTracker_simulatedLocationTriggersImmediately() {
        val closed = GeofencePolygonUtils.closePolygon(sampleSquare)
        val inside = GeoPoint(12.975, 77.595)
        val outside = GeoPoint(12.990, 77.595)

        val tracker = GeofenceTransitionTracker()
        assertEquals(GeofenceTransitionEvent.ENTERED_INITIAL, tracker.evaluate(inside, closed, 5f, isSimulated = true))
        assertEquals(GeofenceTransitionEvent.EXITED, tracker.evaluate(outside, closed, 5f, isSimulated = true))
        assertEquals(GeofenceTransitionEvent.RETURNED_INSIDE, tracker.evaluate(inside, closed, 5f, isSimulated = true))
    }

    @Test
    fun transitionTracker_notifiesWhenFirstConfirmedFixesAreOutside() {
        val closed = GeofencePolygonUtils.closePolygon(sampleSquare)
        val outside = GeoPoint(12.990, 77.595)
        val inside = GeoPoint(12.975, 77.595)

        val tracker = GeofenceTransitionTracker(
            maxAcceptableAccuracyMeters = 35f,
            requiredConsecutiveSamples = 2
        )

        // Starting from UNKNOWN, 2 accurate outside fixes MUST trigger EXITED.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 12f))
        assertEquals(GeofenceTransitionEvent.EXITED, tracker.evaluate(outside, closed, 12f))
        assertEquals(GeofenceInsideStatus.OUTSIDE, tracker.currentStatus)

        // Stays outside -> no repeated notifications.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(outside, closed, 10f))

        // Returns inside -> re-arms for next exit.
        assertEquals(GeofenceTransitionEvent.NONE, tracker.evaluate(inside, closed, 10f))
        assertEquals(GeofenceTransitionEvent.RETURNED_INSIDE, tracker.evaluate(inside, closed, 10f))
    }

    @Test
    fun isPointInsidePolygon_accurateNearBoundaryOfIrregularShape() {
        // Irregular hand-drawn-style concave polygon near 12.97N, 77.59E.
        val irregular = listOf(
            GeoPoint(12.97100, 77.59100),
            GeoPoint(12.97080, 77.59350),
            GeoPoint(12.97220, 77.59500),
            GeoPoint(12.97160, 77.59700),
            GeoPoint(12.97400, 77.59680),
            GeoPoint(12.97350, 77.59380),
            GeoPoint(12.97500, 77.59200),
            GeoPoint(12.97320, 77.59050)
        )
        val validation = GeofencePolygonUtils.validatePolygon(irregular)
        assertTrue(validation is PolygonValidationResult.Valid)
        val closed = (validation as PolygonValidationResult.Valid).closedPolygon

        // ~10m inside bottom edge (12.9710 -> 12.9708)
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.97105, 77.59225), closed))
        // ~10m outside bottom edge
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.97075, 77.59225), closed))
        // Inside concave upper pocket -> MUST be outside
        assertFalse(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.97440, 77.59400), closed))
        // Inside lower right lobe
        assertTrue(GeofencePolygonUtils.isPointInsidePolygon(GeoPoint(12.97280, 77.59600), closed))
    }
}

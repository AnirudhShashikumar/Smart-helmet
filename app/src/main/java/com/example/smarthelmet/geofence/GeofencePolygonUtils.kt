package com.example.smarthelmet.geofence

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin geographical coordinate used for polygon math, persistence,
 * and unit testing without coupling to Android/MapLibre types.
 */
data class GeoPoint(
    val latitude: Double,
    val longitude: Double
) {
    fun isValid(): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0

    fun isSameCoordinate(other: GeoPoint, epsilon: Double = 1e-7): Boolean =
        abs(latitude - other.latitude) <= epsilon &&
            abs(longitude - other.longitude) <= epsilon
}

sealed class PolygonValidationResult {
    data class Valid(
        val closedPolygon: List<GeoPoint>,
        val distinctVertexCount: Int,
        val areaSquareMeters: Double
    ) : PolygonValidationResult()

    data class Invalid(val reason: String) : PolygonValidationResult()
}

object GeofencePolygonUtils {

    private const val EARTH_RADIUS_METERS = 6_371_000.0
    const val MIN_DISTINCT_VERTICES = 3
    const val MIN_AREA_SQUARE_METERS = 100.0
    private const val MIN_VERTEX_SEPARATION_METERS = 0.5
    private const val EDGE_EPSILON_METERS = 0.5

    /**
     * Normalizes raw finger-drawn points by filtering invalid coordinates,
     * removing consecutive near-duplicate points, and optionally stripping a
     * trailing point that duplicates the first vertex.
     */
    fun normalizeOpenVertices(points: List<GeoPoint>): List<GeoPoint> {
        val cleaned = mutableListOf<GeoPoint>()
        for (point in points) {
            if (!point.isValid()) continue
            if (cleaned.isEmpty()) {
                cleaned.add(point)
            } else {
                val dist = haversineDistanceMeters(cleaned.last(), point)
                if (dist >= MIN_VERTEX_SEPARATION_METERS) {
                    cleaned.add(point)
                }
            }
        }
        while (
            cleaned.size > 1 &&
            haversineDistanceMeters(cleaned.first(), cleaned.last()) < MIN_VERTEX_SEPARATION_METERS
        ) {
            cleaned.removeAt(cleaned.lastIndex)
        }
        return cleaned
    }

    /**
     * Returns a closed polygon ring where the first and last coordinates match.
     * Returns emptyList() if fewer than 3 distinct points are present.
     */
    fun closePolygon(points: List<GeoPoint>): List<GeoPoint> {
        val open = normalizeOpenVertices(points)
        if (open.size < MIN_DISTINCT_VERTICES) return emptyList()
        return open + open.first()
    }

    /**
     * Validates a candidate freeform geofence polygon:
     * - at least 3 distinct valid vertices
     * - non-zero area (>= MIN_AREA_SQUARE_METERS)
     * - no self-intersecting edges
     */
    fun validatePolygon(points: List<GeoPoint>): PolygonValidationResult {
        val open = normalizeOpenVertices(points)
        if (open.size < MIN_DISTINCT_VERTICES) {
            return PolygonValidationResult.Invalid(
                "Draw a closed area with at least $MIN_DISTINCT_VERTICES distinct points."
            )
        }

        val closed = open + open.first()
        val area = computeAreaSquareMeters(closed)
        if (!area.isFinite() || area < MIN_AREA_SQUARE_METERS) {
            return PolygonValidationResult.Invalid(
                "Selected area is too small. Draw a larger riding zone."
            )
        }

        if (hasSelfIntersection(open)) {
            return PolygonValidationResult.Invalid(
                "Boundary lines cross each other. Undo or redraw without overlapping edges."
            )
        }

        return PolygonValidationResult.Valid(
            closedPolygon = closed,
            distinctVertexCount = open.size,
            areaSquareMeters = area
        )
    }

    /**
     * Computes polygon area in square meters using a local equirectangular
     * projection centered on the polygon's mean latitude (accurate for riding zones).
     */
    fun computeAreaSquareMeters(points: List<GeoPoint>): Double {
        val open = normalizeOpenVertices(points)
        if (open.size < MIN_DISTINCT_VERTICES) return 0.0

        val refLat = open.sumOf { it.latitude } / open.size
        val refLng = open.sumOf { it.longitude } / open.size

        var sum = 0.0
        for (i in open.indices) {
            val a = toLocalXY(open[i], refLat, refLng)
            val b = toLocalXY(open[(i + 1) % open.size], refLat, refLng)
            sum += (a.first * b.second) - (b.first * a.second)
        }
        return abs(sum) * 0.5
    }

    /**
     * Detects self-intersections between any pair of non-adjacent edges of an open ring.
     */
    fun hasSelfIntersection(openVertices: List<GeoPoint>): Boolean {
        val n = openVertices.size
        if (n < 4) return false

        val refLat = openVertices.sumOf { it.latitude } / n
        val refLng = openVertices.sumOf { it.longitude } / n
        val xy = openVertices.map { toLocalXY(it, refLat, refLng) }

        for (i in 0 until n) {
            val a1 = xy[i]
            val a2 = xy[(i + 1) % n]

            for (j in i + 1 until n) {
                // Skip identical or adjacent edges (including wrap-around edge (n-1, 0)).
                val areAdjacent =
                    j == i ||
                        j == (i + 1) % n ||
                        i == (j + 1) % n
                if (areAdjacent) continue

                val b1 = xy[j]
                val b2 = xy[(j + 1) % n]

                if (segmentsIntersect(a1, a2, b1, b2)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Geographical point-in-polygon check using ray-casting in local planar
     * coordinates centered on the query point, with bounding-box pre-check
     * and boundary-edge inclusion tolerance.
     */
    fun isPointInsidePolygon(
        point: GeoPoint,
        polygon: List<GeoPoint>
    ): Boolean {
        if (!point.isValid()) return false

        val open = normalizeOpenVertices(polygon)
        if (open.size < MIN_DISTINCT_VERTICES) return false

        // Fast bounding-box rejection (with small padding for edge tolerance).
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLng = Double.POSITIVE_INFINITY
        var maxLng = Double.NEGATIVE_INFINITY
        for (v in open) {
            if (v.latitude < minLat) minLat = v.latitude
            if (v.latitude > maxLat) maxLat = v.latitude
            if (v.longitude < minLng) minLng = v.longitude
            if (v.longitude > maxLng) maxLng = v.longitude
        }
        val pad = 0.0001
        if (
            point.latitude < minLat - pad ||
            point.latitude > maxLat + pad ||
            point.longitude < minLng - pad ||
            point.longitude > maxLng + pad
        ) {
            return false
        }

        // Convert to local meters centered on the query point (0, 0).
        val refLat = point.latitude
        val refLng = point.longitude
        val xy = open.map { toLocalXY(it, refLat, refLng) }

        // Treat points sitting directly on an edge or vertex as inside.
        for (i in xy.indices) {
            val a = xy[i]
            val b = xy[(i + 1) % xy.size]
            if (distanceToSegmentMeters(0.0, 0.0, a.first, a.second, b.first, b.second) <= EDGE_EPSILON_METERS) {
                return true
            }
        }

        // Standard ray-casting along +X axis from origin (0, 0).
        var inside = false
        var j = xy.lastIndex
        for (i in xy.indices) {
            val xi = xy[i].first
            val yi = xy[i].second
            val xj = xy[j].first
            val yj = xy[j].second

            val straddlesY = (yi > 0.0) != (yj > 0.0)
            if (straddlesY) {
                val intersectX = xi + ((0.0 - yi) * (xj - xi) / (yj - yi))
                if (intersectX > 0.0) {
                    inside = !inside
                }
            }
            j = i
        }
        return inside
    }

    /**
     * Returns the centroid of the open polygon vertices.
     */
    fun computeCentroid(polygon: List<GeoPoint>): GeoPoint? {
        val open = normalizeOpenVertices(polygon)
        if (open.isEmpty()) return null
        return GeoPoint(
            latitude = open.sumOf { it.latitude } / open.size,
            longitude = open.sumOf { it.longitude } / open.size
        )
    }

    /**
     * Returns a point guaranteed to be inside a valid polygon (tries centroid
     * first, then falls back to midpoints/samples inside concave shapes).
     * Used for testing / simulated location helpers.
     */
    fun findRepresentativeInsidePoint(polygon: List<GeoPoint>): GeoPoint? {
        val open = normalizeOpenVertices(polygon)
        if (open.size < MIN_DISTINCT_VERTICES) return null

        computeCentroid(open)?.let { centroid ->
            if (isPointInsidePolygon(centroid, open)) return centroid
        }

        // Fallback: probe inward from edge midpoints.
        val centroid = computeCentroid(open) ?: return open.first()
        for (i in open.indices) {
            val a = open[i]
            val b = open[(i + 1) % open.size]
            val mid = GeoPoint(
                latitude = (a.latitude + b.latitude) * 0.5,
                longitude = (a.longitude + b.longitude) * 0.5
            )
            for (fraction in listOf(0.15, 0.3, 0.5, 0.7)) {
                val candidate = GeoPoint(
                    latitude = mid.latitude + (centroid.latitude - mid.latitude) * fraction,
                    longitude = mid.longitude + (centroid.longitude - mid.longitude) * fraction
                )
                if (isPointInsidePolygon(candidate, open)) return candidate
            }
        }
        return open.first()
    }

    /**
     * Returns a point comfortably outside the polygon's bounding box for testing.
     */
    fun findRepresentativeOutsidePoint(polygon: List<GeoPoint>): GeoPoint? {
        val open = normalizeOpenVertices(polygon)
        if (open.isEmpty()) return null
        val maxLat = open.maxOf { it.latitude }
        val minLat = open.minOf { it.latitude }
        val midLng = open.sumOf { it.longitude } / open.size
        val span = (maxLat - minLat).coerceAtLeast(0.002)
        return GeoPoint(
            latitude = (maxLat + span * 0.6).coerceAtMost(89.9),
            longitude = midLng
        )
    }

    /**
     * Great-circle distance in meters using the Haversine formula.
     */
    fun haversineDistanceMeters(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLng = normalizeDeltaLngRad(Math.toRadians(b.longitude - a.longitude))
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)

        val sinLat = sin(dLat * 0.5)
        val sinLng = sin(dLng * 0.5)
        val h = sinLat * sinLat + cos(lat1) * cos(lat2) * sinLng * sinLng
        return 2.0 * EARTH_RADIUS_METERS * atan2(sqrt(h), sqrt((1.0 - h).coerceAtLeast(0.0)))
    }

    fun formatArea(areaSquareMeters: Double): String {
        return when {
            areaSquareMeters >= 1_000_000.0 ->
                String.format(java.util.Locale.US, "%.2f km²", areaSquareMeters / 1_000_000.0)
            areaSquareMeters >= 10_000.0 ->
                String.format(java.util.Locale.US, "%.1f ha", areaSquareMeters / 10_000.0)
            else ->
                String.format(java.util.Locale.US, "%.0f m²", areaSquareMeters)
        }
    }

    private fun toLocalXY(
        point: GeoPoint,
        refLatDeg: Double,
        refLngDeg: Double
    ): Pair<Double, Double> {
        val dLatRad = Math.toRadians(point.latitude - refLatDeg)
        val dLngRad = normalizeDeltaLngRad(Math.toRadians(point.longitude - refLngDeg))
        val x = dLngRad * cos(Math.toRadians(refLatDeg)) * EARTH_RADIUS_METERS
        val y = dLatRad * EARTH_RADIUS_METERS
        return x to y
    }

    private fun normalizeDeltaLngRad(deltaRad: Double): Double {
        var d = deltaRad
        while (d > PI) d -= 2.0 * PI
        while (d < -PI) d += 2.0 * PI
        return d
    }

    private fun segmentsIntersect(
        p1: Pair<Double, Double>,
        p2: Pair<Double, Double>,
        q1: Pair<Double, Double>,
        q2: Pair<Double, Double>
    ): Boolean {
        val o1 = orientation(p1, p2, q1)
        val o2 = orientation(p1, p2, q2)
        val o3 = orientation(q1, q2, p1)
        val o4 = orientation(q1, q2, p2)

        if (o1 != o2 && o3 != o4) return true

        if (o1 == 0 && onSegment(p1, q1, p2)) return true
        if (o2 == 0 && onSegment(p1, q2, p2)) return true
        if (o3 == 0 && onSegment(q1, p1, q2)) return true
        if (o4 == 0 && onSegment(q1, p2, q2)) return true

        return false
    }

    private fun orientation(
        a: Pair<Double, Double>,
        b: Pair<Double, Double>,
        c: Pair<Double, Double>
    ): Int {
        val value = (b.second - a.second) * (c.first - b.first) -
            (b.first - a.first) * (c.second - b.second)
        return when {
            abs(value) < 1e-6 -> 0
            value > 0.0 -> 1
            else -> 2
        }
    }

    private fun onSegment(
        a: Pair<Double, Double>,
        b: Pair<Double, Double>,
        c: Pair<Double, Double>
    ): Boolean {
        val eps = 1e-6
        return b.first <= maxOf(a.first, c.first) + eps &&
            b.first + eps >= minOf(a.first, c.first) &&
            b.second <= maxOf(a.second, c.second) + eps &&
            b.second + eps >= minOf(a.second, c.second)
    }

    private fun distanceToSegmentMeters(
        px: Double,
        py: Double,
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double
    ): Double {
        val dx = bx - ax
        val dy = by - ay
        val lengthSq = dx * dx + dy * dy
        if (lengthSq < 1e-12) {
            return sqrt((px - ax) * (px - ax) + (py - ay) * (py - ay))
        }
        val t = (((px - ax) * dx + (py - ay) * dy) / lengthSq).coerceIn(0.0, 1.0)
        val projX = ax + t * dx
        val projY = ay + t * dy
        return sqrt((px - projX) * (px - projX) + (py - projY) * (py - projY))
    }
}

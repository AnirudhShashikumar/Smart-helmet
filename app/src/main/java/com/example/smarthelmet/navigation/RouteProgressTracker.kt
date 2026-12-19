package com.example.smarthelmet.navigation

import kotlin.math.*

data class ProgressUpdate(
    val progress: Progress?,
    val shouldReroute: Boolean,
    val arrived: Boolean
)

class RouteProgressTracker(private val route: NavigationRoute) {
    private var along = 0.0
    private var currentSegment = 0
    private var previous: Fix? = null
    private var lastMatchedMs = 0L
    private var offRouteStart: Fix? = null
    private var offRouteSamples = 0
    private var arrivalSamples = 0

    fun update(fix: Fix, wallTime: Long): ProgressUpdate {
        if (fix.elapsedMs <= (previous?.elapsedMs ?: -1)) return result(wallTime, true)
        val last = previous
        previous = fix
        // Look forward from the last credible match. A nearby loop, parallel road, or
        // overpass should not skip the intersection sequence in the downloaded route.
        val elapsed = if (lastMatchedMs == 0L) 0.0 else (fix.elapsedMs - lastMatchedMs) / 1_000.0
        val lookAhead = (65 + elapsed * max(fix.speed.toDouble(), 6.0) * 1.6).coerceAtMost(700.0)
        val match = match(fix, along - 24, along + lookAhead)
        val tolerance = (fix.accuracy * 1.65 + 12).coerceIn(28.0, 62.0)
        val onRoute = match != null && match.lateral <= tolerance && !match.opposing
        if (!onRoute) {
            arrivalSamples = 0
            if (offRouteStart == null) offRouteStart = fix
            offRouteSamples++
            val first = requireNotNull(offRouteStart)
            val moved = first.coordinate.distanceTo(fix.coordinate)
            val confirmed = offRouteSamples >= 3 && fix.elapsedMs - first.elapsedMs >= 3_000 &&
                moved >= max(20.0, fix.accuracy.toDouble()) && fix.accuracy <= 25
            return result(wallTime, false, confirmed)
        }

        offRouteStart = null
        offRouteSamples = 0
        lastMatchedMs = fix.elapsedMs
        requireNotNull(match)
        val change = match.along - along
        val plausible = last == null || change <= max(30.0, (fix.elapsedMs - last.elapsedMs) / 1000.0 *
            max(fix.speed.toDouble(), last.speed.toDouble()) * 2 + fix.accuracy)
        if ((fix.speed >= 1f || last == null || change > fix.accuracy * 1.6) && change >= 0 && plausible) {
            along = match.along
            currentSegment = match.segment
        }

        val nearEnd = route.length - along <= 24 && fix.coordinate.distanceTo(route.end) <= 29 &&
            fix.accuracy <= 20 && match.lateral <= 18 && route.length - match.along <= 22
        arrivalSamples = if (nearEnd) arrivalSamples + 1 else 0
        return result(wallTime, true, arrived = arrivalSamples >= 2)
    }

    private fun result(
        wallTime: Long, onCourse: Boolean, reroute: Boolean = false, arrived: Boolean = false
    ): ProgressUpdate {
        val moves = route.maneuvers
        // Hold a turn through the intersection. The following turn can take priority
        // earlier when the provider reports tightly spaced maneuvers.
        val nextIndex = (1 until moves.size).firstOrNull { index ->
            val move = moves[index]
            val gap = moves.getOrNull(index + 1)?.let { it.atMeters - move.atMeters } ?: 30.0
            along <= move.atMeters + (gap * 0.25).coerceIn(1.0, 10.0)
        } ?: moves.lastIndex
        val next = moves[nextIndex]
        val stepIndex = moves.indexOfLast { it.atMeters <= along }.coerceAtLeast(0)
        val step = moves[stepIndex]
        val followingStep = moves.getOrNull(stepIndex + 1)
        val consumed = if (followingStep == null) route.duration else {
            val fraction = ((along - step.atMeters) /
                (followingStep.atMeters - step.atMeters).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            step.secondsFromStart + fraction * (followingStep.secondsFromStart - step.secondsFromStart)
        }
        val remainingSeconds = (route.duration - consumed).coerceAtLeast(0.0)
        return ProgressUpdate(
            Progress(currentSegment, along, next, (next.atMeters - along).coerceAtLeast(0.0),
                moves.getOrNull(nextIndex + 1)?.takeUnless { it.direction == Direction.ARRIVAL },
                route.distance * (1 - along / route.length).coerceIn(0.0, 1.0), remainingSeconds,
                wallTime + (remainingSeconds * 1_000).toLong(), onCourse),
            reroute, arrived
        )
    }

    private data class Match(val segment: Int, val along: Double, val lateral: Double, val opposing: Boolean)

    private fun match(fix: Fix, start: Double, end: Double): Match? {
        val points = route.geometry
        val cumulative = route.cumulative
        val meterPerDegree = 111_195.0
        val longitudeScale = cos(Math.toRadians(fix.coordinate.lat)) * meterPerDegree
        fun x(coordinate: Coordinate) =
            ((coordinate.lon - fix.coordinate.lon + 540) % 360 - 180) * longitudeScale
        fun y(coordinate: Coordinate) = (coordinate.lat - fix.coordinate.lat) * meterPerDegree
        val index = cumulative.binarySearch(start)
        var segment = (if (index >= 0) index - 1 else -index - 2).coerceAtLeast(0)
        var best: Match? = null
        var bestScore = Double.POSITIVE_INFINITY
        while (segment < points.lastIndex && cumulative[segment] <= end) {
            val a = points[segment]
            val b = points[segment + 1]
            val ax = x(a)
            val ay = y(a)
            val dx = x(b) - ax
            val dy = y(b) - ay
            val norm = dx * dx + dy * dy
            if (norm > 0) {
                val t = (-(ax * dx + ay * dy) / norm).coerceIn(0.0, 1.0)
                val lateral = hypot(ax + t * dx, ay + t * dy)
                val meters = cumulative[segment] + t * (cumulative[segment + 1] - cumulative[segment])
                if (meters in start..end) {
                    val headingError = fix.movementBearing?.let {
                        val course = Math.toDegrees(atan2(dx, dy))
                        abs((course - it + 540) % 360 - 180)
                    } ?: 0.0
                    val score = lateral + headingError / 180 * 24 + abs(meters - along) * 0.04
                    if (score < bestScore) {
                        bestScore = score
                        best = Match(segment, meters, lateral, headingError >= 105)
                    }
                }
            }
            segment++
        }
        return best
    }
}

internal class RerouteBackoff {
    private var nextAttempt = 0L
    private var failures = 0
    fun begin(now: Long): Boolean {
        if (now < nextAttempt) return false
        nextAttempt = now + 15_000
        return true
    }
    fun failed(now: Long) {
        failures = (failures + 1).coerceAtMost(4)
        nextAttempt = now + (15_000L shl (failures - 1)).coerceAtMost(120_000L)
    }
    fun accepted() { failures = 0 }
}

internal class AnnouncementScheduler {
    private var current: Maneuver? = null
    private var lastStage = -1

    fun prompt(progress: Progress, speed: Float): String? {
        if (!progress.onCourse) return null
        val move = progress.next
        if (move != current) {
            current = move
            lastStage = -1
        }
        val distance = progress.nextDistance
        if (distance <= 0 || move.direction == Direction.ARRIVAL) return null
        val early = (speed * (if (move.complex) 29 else 23)).coerceIn(150f, 720f)
        val near = (speed * 9).coerceIn(45f, 260f)
        val immediate = (speed * 3.5f).coerceIn(16f, 85f)
        val stage = when {
            distance <= immediate -> 2
            distance <= near -> 1
            distance <= early -> 0
            else -> return null
        }
        if (stage <= lastStage) return null
        lastStage = stage
        return if (stage == 2 && distance <= 20) move.instruction else {
            val spoken = if (distance >= 100) "${(distance / 25).roundToInt() * 25} metres"
            else "${(distance / 10).roundToInt() * 10} metres"
            "In $spoken, ${move.instruction.replaceFirstChar { it.lowercase() }}"
        }
    }
}

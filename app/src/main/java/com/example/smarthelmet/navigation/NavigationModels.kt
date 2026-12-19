package com.example.smarthelmet.navigation

import kotlin.math.*

data class Coordinate(val lat: Double, val lon: Double) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0)
    }

    fun distanceTo(other: Coordinate): Double {
        val latitude = Math.toRadians(other.lat - lat)
        val longitude = Math.toRadians(other.lon - lon)
        val a = sin(latitude / 2).pow(2) +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) * sin(longitude / 2).pow(2)
        return 12_742_000 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    companion object {
        fun parse(text: String): Coordinate? {
            val (lat, lon) = text.trim().split(',').takeIf { it.size == 2 } ?: return null
            return create(lat.trim().toDoubleOrNull() ?: return null, lon.trim().toDoubleOrNull() ?: return null)
        }

        fun create(lat: Double, lon: Double): Coordinate? =
            if (lat in -90.0..90.0 && lon in -180.0..180.0) Coordinate(lat, lon) else null
    }
}

data class Destination(
    val name: String,
    val address: String,
    val coordinate: Coordinate,
    val category: String = ""
)

data class Fix(
    val coordinate: Coordinate,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float?,
    val elapsedMs: Long
) {
    fun usable(now: Long) = now - elapsedMs in 0..8_000L && accuracy in 0f..35f
    val movementBearing get() = bearing?.takeIf { speed >= 3f }
}

enum class Direction { LEFT, RIGHT, STRAIGHT, U_TURN, ROUNDABOUT, ARRIVAL }

data class Maneuver(
    val direction: Direction,
    val instruction: String,
    val atMeters: Double,
    val secondsFromStart: Double,
    val complex: Boolean = false
)

class NavigationRoute(
    val geometry: List<Coordinate>,
    val distance: Double,
    val duration: Double,
    val maneuvers: List<Maneuver>
) {
    val cumulative = DoubleArray(geometry.size).also { meters ->
        for (i in 1 until geometry.size) meters[i] = meters[i - 1] + geometry[i - 1].distanceTo(geometry[i])
    }
    val length get() = cumulative.last()
    val end get() = geometry.last()
}

data class RoutePlan(
    val destination: Destination,
    val routes: List<NavigationRoute>,
    val selected: Int = 0
) {
    val route get() = routes[selected]
}

data class Progress(
    val segment: Int,
    val traveled: Double,
    val next: Maneuver,
    val nextDistance: Double,
    val following: Maneuver?,
    val remaining: Double,
    val seconds: Double,
    val etaMs: Long,
    val onCourse: Boolean
)

sealed interface NavigationState {
    data object Idle : NavigationState
    data class WaitingForFix(val destination: Destination) : NavigationState
    data class Planning(val destination: Destination) : NavigationState
    data class Preview(val plan: RoutePlan) : NavigationState
    data class PlanError(val destination: Destination, val message: String) : NavigationState
    data class Active(val plan: RoutePlan, val progress: Progress?, val status: Status) : NavigationState
    data class Arrived(val plan: RoutePlan) : NavigationState

    enum class Status { GUIDING, LOCATING, CHECKING_ROUTE, REROUTING, REROUTE_FAILED }
}

fun NavigationState.plan(): RoutePlan? = when (this) {
    is NavigationState.Preview -> plan
    is NavigationState.Active -> plan
    is NavigationState.Arrived -> plan
    else -> null
}

fun NavigationState.destination(): Destination? = when (this) {
    is NavigationState.WaitingForFix -> destination
    is NavigationState.Planning -> destination
    is NavigationState.PlanError -> destination
    else -> plan()?.destination
}

fun distanceLabel(meters: Double): String = when {
    meters >= 1_000 -> "%.1f km".format(meters / 1_000)
    meters >= 100 -> "${(meters / 10).roundToInt() * 10} m"
    else -> "${(meters / 5).roundToInt() * 5} m"
}

fun durationLabel(seconds: Double): String {
    val minutes = ceil(seconds / 60).toInt().coerceAtLeast(1)
    return if (minutes >= 60) "${minutes / 60} hr ${minutes % 60} min" else "$minutes min"
}

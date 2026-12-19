package com.example.smarthelmet.navigation

import com.example.smarthelmet.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface GeocodingProvider {
    suspend fun search(query: String, bias: Coordinate?): List<Destination>
    suspend fun reverse(coordinate: Coordinate): Destination?
}

interface RoutingProvider {
    suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean): List<NavigationRoute>
}

internal fun providerUrl(base: String, path: String): String {
    if (base.isBlank()) throw IOException("Navigation provider is not configured for this build.")
    val uri = URI(base)
    if (uri.scheme != "https" || uri.host == null || uri.userInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null
    ) throw IOException("Navigation provider requires an HTTPS base URL.")
    return base.trimEnd('/') + path
}

private val networkWorkers = Executors.newFixedThreadPool(3)

internal suspend fun requestJson(url: String): JSONObject = suspendCancellableCoroutine { continuation ->
    val connection = URI(url).toURL().openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 7_000
    connection.instanceFollowRedirects = false
    connection.setRequestProperty("Accept", "application/json")
    connection.setRequestProperty("User-Agent", "SHELMET-Navigation/1.0")
    val request = networkWorkers.submit {
        try {
            val code = connection.responseCode
            if (code == 429) throw IOException("Provider is busy. Try again shortly.")
            if (code !in 200..299) throw IOException("Provider could not complete the request.")
            val content = connection.inputStream.bufferedReader().use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(8_192)
                var count = reader.read(buffer)
                while (count != -1) {
                    result.append(buffer, 0, count)
                    if (result.length > 8_000_000) throw IOException("Route response is too large.")
                    count = reader.read(buffer)
                }
                result.toString()
            }
            continuation.resume(JSONObject(content))
        } catch (failure: Exception) {
            // Never propagate URLs containing queries or coordinates to logs or the UI.
            continuation.resumeWithException(
                IOException(when {
                    failure is java.net.SocketTimeoutException -> "The request timed out. Try again."
                    failure.message == "Provider is busy. Try again shortly." -> failure.message
                    else -> "The provider is unavailable. Check your connection and try again."
                })
            )
        } finally {
            connection.disconnect()
        }
    }
    continuation.invokeOnCancellation {
        request.cancel(true)
        // Interrupt the socket off the caller's thread where possible. Connect/read are also bounded.
        kotlinx.coroutines.Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
            connection.disconnect()
        }
    }
}

class PhotonGeocoder(private val base: String = BuildConfig.PHOTON_URL) : GeocodingProvider {
    override suspend fun search(query: String, bias: Coordinate?): List<Destination> {
        val parameters = "q=" + URLEncoder.encode(query, "UTF-8") + "&limit=9"
        // The public demo receives the submitted text only. Configured providers receive
        // neighbourhood-scale bias so autocomplete never needs to send the rider's exact fix.
        val location = bias?.takeUnless { base.trimEnd('/') == "https://photon.komoot.io" }?.let {
            val lat = kotlin.math.round(it.lat * 100) / 100
            val lon = kotlin.math.round(it.lon * 100) / 100
            "&lat=$lat&lon=$lon&zoom=13"
        }.orEmpty()
        return parsePlaces(requestJson(providerUrl(base, "/api/?$parameters$location")))
    }

    override suspend fun reverse(coordinate: Coordinate): Destination? =
        parsePlaces(requestJson(providerUrl(base, "/reverse/?lat=${coordinate.lat}&lon=${coordinate.lon}&limit=1")))
            .firstOrNull()

    internal fun parsePlaces(response: JSONObject): List<Destination> {
        val features = response.getJSONArray("features")
        return (0 until features.length()).mapNotNull { i ->
            val feature = features.optJSONObject(i) ?: return@mapNotNull null
            val coordinate = feature.optJSONObject("geometry")?.optJSONArray("coordinates")?.coordinate()
                ?: return@mapNotNull null
            val properties = feature.optJSONObject("properties") ?: return@mapNotNull null
            val street = listOf(properties.optString("housenumber"), properties.optString("street"))
                .filter(String::isNotBlank).joinToString(" ")
            val name = properties.optString("name").ifBlank { street }.ifBlank {
                listOf("locality", "district", "city", "postcode").firstNotNullOfOrNull {
                    properties.optString(it).takeIf(String::isNotBlank)
                }.orEmpty()
            }.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val address = (listOf(street) + listOf("district", "city", "county", "state", "postcode", "country")
                .map { properties.optString(it) })
                .filter { it.isNotBlank() && !it.equals(name, true) }.distinct().joinToString(", ")
            val category = properties.optString("osm_value").takeUnless { it in setOf("yes", "no", "unknown") }
                .orEmpty().replace('_', ' ').replaceFirstChar { it.titlecase(Locale.getDefault()) }
            Destination(name, address, coordinate, category)
        }.fold(mutableListOf()) { results, destination ->
            if (results.none {
                it.name.equals(destination.name, ignoreCase = true) &&
                    it.coordinate.distanceTo(destination.coordinate) < 45
            }) results.add(destination)
            results
        }
    }
}

class OsrmRouter(private val base: String = BuildConfig.OSRM_URL) : RoutingProvider {
    override suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean): List<NavigationRoute> {
        val from = origin.coordinate
        val to = destination.coordinate
        val bearings = origin.movementBearing?.let { "&bearings=${it.toInt().mod(360)},65;" }.orEmpty()
        val path = "/route/v1/driving/${from.lon},${from.lat};${to.lon},${to.lat}" +
            "?steps=true&geometries=geojson&overview=false&alternatives=$alternatives&radiuses=100;150$bearings"
        val result = requestJson(providerUrl(base, path))
        return parseRoutes(result).filter {
            it.geometry.first().distanceTo(from) <= 120 && it.end.distanceTo(to) <= 175
        }.ifEmpty { throw IOException("No road route connects these locations.") }
    }

    internal fun parseRoutes(response: JSONObject): List<NavigationRoute> {
        if (response.optString("code") != "Ok") throw IOException("No road route connects these locations.")
        val routes = response.getJSONArray("routes")
        return (0 until minOf(routes.length(), 3)).mapNotNull { index ->
            runCatching { parseRoute(routes.getJSONObject(index)) }.getOrNull()
        }.ifEmpty { throw IOException("The provider returned no usable guidance.") }
    }

    private fun parseRoute(json: JSONObject): NavigationRoute {
        val distance = json.getDouble("distance")
        val duration = json.getDouble("duration")
        require(distance.isFinite() && distance > 0 && duration.isFinite() && duration > 0)
        val legs = json.getJSONArray("legs")
        val geometry = mutableListOf<Coordinate>()
        val instructions = mutableListOf<Maneuver>()
        var meters = 0.0
        var seconds = 0.0
        for (legIndex in 0 until legs.length()) {
            val steps = legs.getJSONObject(legIndex).getJSONArray("steps")
            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                val maneuver = step.getJSONObject("maneuver")
                val type = maneuver.getString("type")
                val points = step.getJSONObject("geometry").getJSONArray("coordinates")
                require(points.length() > 0)
                val start = points.getJSONArray(0).coordinate() ?: error("Invalid route coordinate")
                require(geometry.lastOrNull()?.distanceTo(start)?.let { it < 5.0 } != false)
                val (direction, instruction) = formatManeuver(
                    type, maneuver.optString("modifier"), step.optString("name").ifBlank { step.optString("ref") },
                    maneuver.optInt("exit"), maneuver.optInt("bearing_after", -1)
                )
                instructions += Maneuver(direction, instruction, meters, seconds,
                    direction == Direction.ROUNDABOUT || type == "off ramp" || type == "fork")
                for (p in 0 until points.length()) {
                    val point = points.getJSONArray(p).coordinate() ?: error("Invalid route coordinate")
                    if (point == geometry.lastOrNull()) continue
                    meters += geometry.lastOrNull()?.distanceTo(point) ?: 0.0
                    geometry += point
                }
                val stepSeconds = step.getDouble("duration")
                require(stepSeconds.isFinite() && stepSeconds >= 0)
                seconds += stepSeconds
            }
        }
        require(geometry.size >= 2 && meters > 0 && instructions.last().direction == Direction.ARRIVAL)
        return NavigationRoute(geometry.toList(), distance, duration, instructions.toList())
    }
}

private fun JSONArray.coordinate() = Coordinate.create(optDouble(1), optDouble(0))

internal fun formatManeuver(
    type: String, modifier: String, road: String, exit: Int, bearing: Int
): Pair<Direction, String> {
    val direction = when {
        type == "arrive" -> Direction.ARRIVAL
        type in setOf("roundabout", "rotary", "roundabout turn") -> Direction.ROUNDABOUT
        modifier == "uturn" -> Direction.U_TURN
        modifier.endsWith("left") -> Direction.LEFT
        modifier.endsWith("right") -> Direction.RIGHT
        else -> Direction.STRAIGHT
    }
    val side = when {
        modifier.endsWith("left") -> "left"
        modifier.endsWith("right") -> "right"
        else -> ""
    }
    val action = when {
        type == "arrive" -> return direction to if (side.isEmpty()) "Arrive at your destination" else "Your destination is on the $side"
        direction == Direction.ROUNDABOUT -> if (exit > 0) "At the roundabout, take exit $exit" else "Enter the roundabout"
        direction == Direction.U_TURN -> "Make a U-turn when permitted"
        type == "depart" -> if (bearing in 0..359) {
            val cardinal = listOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")
            "Head ${cardinal[((bearing + 22.5) / 45).toInt() % 8]}"
        } else "Head out"
        type == "off ramp" -> if (side.isEmpty()) "Take the exit" else "Take the exit on the $side"
        type == "on ramp" -> if (side.isEmpty()) "Take the ramp" else "Take the ramp on the $side"
        type == "fork" && side.isNotEmpty() -> "Keep $side"
        type == "merge" -> if (side.isEmpty()) "Merge" else "Merge $side"
        type.startsWith("exit ") -> "Exit the roundabout"
        modifier.startsWith("slight") && side.isNotEmpty() -> "Bear $side"
        modifier.startsWith("sharp") && side.isNotEmpty() -> "Turn sharply $side"
        side.isNotEmpty() -> "Turn $side"
        else -> "Continue straight"
    }
    return direction to when {
        road.isBlank() -> action
        type == "depart" || action == "Continue straight" -> "$action on $road"
        else -> "$action onto $road"
    }
}

internal fun coordinateLabel(value: Coordinate) = String.format(Locale.ROOT, "%.6f, %.6f", value.lat, value.lon)

package com.example.smarthelmet.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import com.example.smarthelmet.database.RideEntity
import com.example.smarthelmet.speedGradientFeatureCollection
import org.maplibre.android.style.expressions.Expression
import kotlin.math.abs

internal enum class MapCamera { FOLLOW, OVERVIEW, EXPLORE }

internal fun Location.toNavigationFix(): Fix? = Coordinate.create(latitude, longitude)?.let {
    Fix(it, if (hasAccuracy()) accuracy else Float.POSITIVE_INFINITY, if (hasSpeed()) speed else 0f,
        bearing.takeIf { hasBearing() && (!hasBearingAccuracy() || bearingAccuracyDegrees <= 45) },
        elapsedRealtimeNanos / 1_000_000)
}

@Composable
@SuppressLint("MissingPermission")
internal fun NavigationMap(
    phoneLocation: Location?,
    state: NavigationState,
    rawRide: List<Point>,
    matchedRide: List<Point>,
    history: RideEntity?,
    scrub: Coordinate?,
    camera: MapCamera,
    cameraRequest: Int,
    bottomInset: Int,
    topInset: Int,
    onExplore: () -> Unit,
    onPin: (Coordinate) -> Unit
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val density = LocalDensity.current.density
    val pinHandler by rememberUpdatedState(onPin)
    val exploreHandler by rememberUpdatedState(onExplore)
    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context, MapLibreMapOptions.createFromAttributes(context).camera(
            CameraPosition.Builder().target(LatLng(12.9716, 77.5946)).zoom(11.0).build()))
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var lastBearing by remember { mutableStateOf<Double?>(null) }
    var lastCamera by remember { mutableStateOf<LatLng?>(null) }

    DisposableEffect(mapView, owner) {
        var started = false
        var resumed = false
        var disposed = false
        mapView.onCreate(null)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { mapView.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> { mapView.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> if (resumed) { mapView.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> if (started) { mapView.onStop(); started = false }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        mapView.getMapAsync { instance ->
            if (!disposed) {
                map = instance
                instance.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) exploreHandler()
                }
                instance.addOnMapLongClickListener { position ->
                    Coordinate.create(position.latitude, position.longitude)?.let(pinHandler)
                    true
                }
                instance.setStyle("https://tiles.openfreemap.org/styles/liberty") { newStyle ->
                    if (!disposed) {
                        installNavigationLayers(newStyle)
                        style = newStyle
                    }
                }
            }
        }
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(observer)
            if (resumed) mapView.onPause()
            if (started) mapView.onStop()
            mapView.onDestroy()
        }
    }
    AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

    val plan = state.plan()
    val destination = state.destination()
    val route = plan?.route
    val active = state as? NavigationState.Active
    val progress = active?.progress
    val degraded = active != null && active.status != NavigationState.Status.GUIDING
    val segment = progress?.segment ?: 0

    LaunchedEffect(style, route, segment, degraded, state is NavigationState.Arrived) {
        val done = if (state is NavigationState.Arrived) route?.geometry.orEmpty()
        else route?.geometry?.take(segment + 1).orEmpty()
        val remaining = if (state is NavigationState.Arrived) emptyList() else route?.geometry?.drop(segment).orEmpty()
        style?.line("route-completed", done.map(Coordinate::point))
        style?.line("route-primary", remaining.map(Coordinate::point))
        style?.getLayerAs<LineLayer>("route-core")?.setProperties(lineColor(if (degraded) "#64748B" else "#168BFF"))
    }
    LaunchedEffect(style, plan, destination) {
        val alternatives = plan?.routes.orEmpty().filter { it !== route }
        style?.getSourceAs<GeoJsonSource>("route-alternates")?.setGeoJson(
            FeatureCollection.fromFeatures(alternatives.map { Feature.fromGeometry(LineString.fromLngLats(it.geometry.map(Coordinate::point))) }))
        style?.marker("route-destination", destination?.coordinate?.point())
        style?.marker("route-start", route?.geometry?.firstOrNull()?.point())
    }
    LaunchedEffect(style, history, rawRide, matchedRide, route) {
        val samples = history?.speedHistory?.filter { it.hasLocation }.orEmpty()
        style?.getSourceAs<GeoJsonSource>("ride-speed")?.setGeoJson(speedGradientFeatureCollection(samples))
        val recording = if (history == null) {
            if (matchedRide.size > 1) matchedRide else rawRide
        } else {
            history.matchedRoutePoints.ifEmpty { history.rawRoutePoints }
        }
        style?.line("ride-trace", if (route == null && samples.size < 2) recording else emptyList())
    }
    LaunchedEffect(style, scrub) { style?.marker("ride-scrub", scrub?.point()) }

    LaunchedEffect(map, style, bottomInset, topInset) {
        val settings = map?.uiSettings ?: return@LaunchedEffect
        settings.setCompassMargins(0, topInset + (8 * density).toInt(), (16 * density).toInt(), 0)
        settings.setAttributionMargins((12 * density).toInt(), 0, 0, bottomInset + (4 * density).toInt())
        settings.setLogoMargins((45 * density).toInt(), 0, 0, bottomInset + (4 * density).toInt())
    }
    LaunchedEffect(map, style, phoneLocation, history) {
        val currentStyle = style ?: return@LaunchedEffect
        val component = map?.locationComponent ?: return@LaunchedEffect
        val permitted = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        if (permitted && !component.isLocationComponentActivated) {
            component.activateLocationComponent(LocationComponentActivationOptions.builder(context, currentStyle)
                .useDefaultLocationEngine(false).build())
            component.cameraMode = CameraMode.NONE
            component.renderMode = RenderMode.GPS
        }
        if (component.isLocationComponentActivated) {
            component.isLocationComponentEnabled = permitted && history == null && phoneLocation != null
            if (component.isLocationComponentEnabled) phoneLocation?.let(component::forceLocationUpdate)
        }
    }

    LaunchedEffect(map, style, camera, cameraRequest, route, destination, history, bottomInset, topInset) {
        val instance = map ?: return@LaunchedEffect
        if (style == null || (camera != MapCamera.OVERVIEW && history == null)) return@LaunchedEffect
        val points = history?.let { it.matchedRoutePoints.ifEmpty { it.rawRoutePoints }.map { p -> LatLng(p.latitude(), p.longitude()) } }
            ?: route?.geometry?.map { LatLng(it.lat, it.lon) }
            ?: destination?.let { listOf(LatLng(it.coordinate.lat, it.coordinate.lon)) }.orEmpty()
        if (points.isEmpty()) return@LaunchedEffect
        instance.moveCamera(CameraUpdateFactory.newCameraPosition(
            CameraPosition.Builder(instance.cameraPosition).bearing(0.0).tilt(0.0).build()))
        val margin = (38 * density).toInt()
        val bottom = bottomInset.coerceAtMost((mapView.height * .58).toInt())
        val top = topInset.coerceAtMost((mapView.height * .30).toInt())
        if (points.size >= 2 && points.first() != points.last() && mapView.height > top + bottom + margin * 2) {
            val bounds = LatLngBounds.Builder().includes(points).build()
            instance.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, margin, top + margin, margin, bottom + margin), 300)
        } else {
            instance.animateCamera(CameraUpdateFactory.newLatLngZoom(points.last(), 15.5), 300)
        }
    }

    LaunchedEffect(map, style, phoneLocation, camera, cameraRequest, bottomInset, active != null, history) {
        val instance = map ?: return@LaunchedEffect
        val fix = phoneLocation?.toNavigationFix()?.takeIf { it.usable(SystemClock.elapsedRealtime()) }
            ?: return@LaunchedEffect
        if (style == null || camera != MapCamera.FOLLOW || history != null) return@LaunchedEffect
        val position = LatLng(fix.coordinate.lat, fix.coordinate.lon)
        val bearing = if (active != null) {
            val reported = fix.movementBearing?.toDouble()
            val previous = lastBearing
            if (reported != null && previous != null) {
                val difference = (reported - previous + 540) % 360 - 180
                if (abs(difference) >= 5) (previous + difference * 0.42 + 360) % 360 else previous
            } else reported ?: previous ?: 0.0
        } else 0.0
        lastBearing = bearing
        val zoom = when {
            active == null -> 16.5
            fix.speed > 24 -> 15.5
            fix.speed > 14 -> 16.2
            else -> 17.0
        }
        // Camera padding shifts the rider's screen anchor independently of GPS smoothing.
        val padding = if (active != null) mapView.height * .14 else 0.0
        val update = CameraPosition.Builder().target(position).zoom(zoom).bearing(bearing)
            .tilt(if (active != null) 32.0 else 0.0).padding(0.0, padding, 0.0, 0.0).build()
        if (lastCamera != position || instance.cameraPosition != update) {
            instance.easeCamera(CameraUpdateFactory.newCameraPosition(update), 530)
            lastCamera = position
        }
    }
}

private fun Coordinate.point() = Point.fromLngLat(lon, lat)

private fun Style.line(name: String, points: List<Point>) {
    val source = getSourceAs<GeoJsonSource>(name) ?: return
    if (points.size >= 2) source.setGeoJson(LineString.fromLngLats(points))
    else source.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
}

private fun Style.marker(name: String, point: Point?) {
    val source = getSourceAs<GeoJsonSource>(name) ?: return
    if (point != null) source.setGeoJson(point)
    else source.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
}

private fun installNavigationLayers(style: Style) {
    val anchor = style.layers.firstOrNull { it is org.maplibre.android.style.layers.SymbolLayer }?.id
    fun add(layer: org.maplibre.android.style.layers.Layer) {
        if (anchor == null) style.addLayer(layer) else style.addLayerBelow(layer, anchor)
    }
    listOf("ride-trace", "ride-speed", "route-alternates", "route-completed", "route-primary",
        "route-start", "route-destination", "ride-scrub").forEach { style.addSource(GeoJsonSource(it)) }
    fun line(id: String, source: String, color: String, width: Float) = LineLayer(id, source).withProperties(
        lineColor(color), lineWidth(width), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND))
    add(line("ride-line", "ride-trace", "#30A9B8", 4f))
    add(line("ride-speed-line", "ride-speed", "#55D6E5", 5f).withProperties(lineColor(
        Expression.interpolate(Expression.linear(), Expression.get("speed"),
            Expression.stop(0, Expression.color(android.graphics.Color.rgb(78, 174, 222))),
            Expression.stop(35, Expression.color(android.graphics.Color.rgb(48, 209, 88))),
            Expression.stop(85, Expression.color(android.graphics.Color.rgb(255, 179, 64)))))))
    add(line("route-alternates-line", "route-alternates", "#647D9D", 4f))
    add(line("route-completed-line", "route-completed", "#536579", 5f))
    add(line("route-casing", "route-primary", "#103663", 9f))
    add(line("route-core", "route-primary", "#168BFF", 6f))
    listOf("route-start" to "#55D6E5", "route-destination" to "#168BFF", "ride-scrub" to "#FFB340")
        .forEach { (id, color) ->
            style.addLayer(CircleLayer("$id-marker", id).withProperties(circleColor(color),
                circleRadius(if (id == "route-destination") 10f else 7f),
                circleStrokeWidth(3f), circleStrokeColor("#FFFFFF")))
        }
}

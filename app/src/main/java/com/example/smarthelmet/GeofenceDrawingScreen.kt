package com.example.smarthelmet

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.PointF
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import com.example.smarthelmet.geofence.GeoPoint
import com.example.smarthelmet.geofence.GeofenceManager
import com.example.smarthelmet.geofence.GeofenceMapHelpers
import com.example.smarthelmet.geofence.GeofencePolygonUtils
import com.example.smarthelmet.geofence.PolygonValidationResult
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import kotlin.math.hypot

@Composable
fun GeofenceDrawingScreen(
    navController: NavController,
    borrowerName: String,
    speedLimitKmh: Int,
    currentLatStr: String,
    currentLngStr: String,
    currentAccuracyStr: String
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    MapLibre.getInstance(context)

    val initialLat = currentLatStr.toDoubleOrNull() ?: 12.9716
    val initialLng = currentLngStr.toDoubleOrNull() ?: 77.5946
    val hasLiveFix = currentLatStr.toDoubleOrNull() != null && currentLngStr.toDoubleOrNull() != null

    var mapInstance by remember { mutableStateOf<MapLibreMap?>(null) }
    var styleReady by remember { mutableStateOf(false) }
    var isDrawingMode by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }

    val drawnPoints = remember { mutableStateListOf<GeoPoint>() }
    val undoHistory = remember { mutableStateListOf<List<GeoPoint>>() }
    var pendingPolygon by remember { mutableStateOf<List<GeoPoint>?>(null) }

    fun commitActivation(polygon: List<GeoPoint>) {
        if (isSaving) return
        isSaving = true
        scope.launch {
            val initialGeo = if (hasLiveFix) GeoPoint(initialLat, initialLng) else null
            val initialAcc = currentAccuracyStr.toFloatOrNull()
            when (
                val result = GeofenceManager.activateGeofence(
                    context = context,
                    rawPolygon = polygon,
                    borrowerName = borrowerName,
                    speedLimitKmh = speedLimitKmh,
                    initialLocation = initialGeo,
                    initialAccuracyMeters = initialAcc
                )
            ) {
                is PolygonValidationResult.Valid -> {
                    LocationService.startGeofenceMonitoring(context)
                    navController.popBackStack()
                }

                is PolygonValidationResult.Invalid -> {
                    Toast.makeText(context, result.reason, Toast.LENGTH_SHORT).show()
                    isSaving = false
                }
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        pendingPolygon?.let { pts ->
            pendingPolygon = null
            commitActivation(pts)
        }
    }

    BackHandler {
        navController.popBackStack()
    }

    val mapView = remember {
        val options = MapLibreMapOptions.createFromAttributes(context).apply {
            camera(
                CameraPosition.Builder()
                    .target(LatLng(initialLat, initialLng))
                    .zoom(if (hasLiveFix) 15.5 else 13.0)
                    .tilt(0.0)
                    .build()
            )
        }
        MapView(context, options)
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> mapView.onCreate(null)
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    LaunchedEffect(mapInstance, isDrawingMode) {
        mapInstance?.uiSettings?.apply {
            isScrollGesturesEnabled = !isDrawingMode
            isZoomGesturesEnabled = !isDrawingMode
            isRotateGesturesEnabled = false
            isTiltGesturesEnabled = false
            isDoubleTapGesturesEnabled = !isDrawingMode
        }
    }

    fun pushGeometryToMap(points: List<GeoPoint>) {
        mapInstance?.getStyle { style ->
            GeofenceMapHelpers.updateGeofenceGeometry(style, points)
        }
    }

    LaunchedEffect(styleReady, drawnPoints.size) {
        if (styleReady) {
            pushGeometryToMap(drawnPoints.toList())
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 1. Live MapLibre Map
        AndroidView(
            factory = {
                mapView.apply {
                    getMapAsync { map ->
                        mapInstance = map
                        map.uiSettings.isRotateGesturesEnabled = false
                        map.uiSettings.isTiltGesturesEnabled = false
                        map.uiSettings.isCompassEnabled = false

                        map.setStyle(GeofenceMapHelpers.MAP_STYLE_URL) { style ->
                            GeofenceMapHelpers.installGeofenceLayers(
                                style = style,
                                includeBikeMarker = false
                            )
                            styleReady = true
                            pushGeometryToMap(drawnPoints.toList())

                            val fineGranted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.ACCESS_FINE_LOCATION
                            ) == PackageManager.PERMISSION_GRANTED
                            val coarseGranted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            ) == PackageManager.PERMISSION_GRANTED

                            if (fineGranted || coarseGranted) {
                                try {
                                    map.locationComponent.apply {
                                        activateLocationComponent(
                                            LocationComponentActivationOptions
                                                .builder(context, style)
                                                .build()
                                        )
                                        isLocationComponentEnabled = true
                                        cameraMode = CameraMode.NONE
                                        renderMode = RenderMode.NORMAL
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Transparent drawing touch layer active only when Drawing Mode is ON.
        if (isDrawingMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(mapInstance) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            val map = mapInstance ?: return@awaitEachGesture

                            undoHistory.add(drawnPoints.toList())
                            var lastScreenPos = down.position

                            fun appendScreenPoint(pos: Offset) {
                                val latLng = try {
                                    map.projection.fromScreenLocation(PointF(pos.x, pos.y))
                                } catch (_: Exception) {
                                    null
                                } ?: return

                                val geo = GeoPoint(latLng.latitude, latLng.longitude)
                                if (!geo.isValid()) return

                                drawnPoints.add(geo)
                                map.getStyle { style ->
                                    GeofenceMapHelpers.updateGeofenceGeometry(
                                        style,
                                        drawnPoints.toList()
                                    )
                                }
                            }

                            appendScreenPoint(down.position)
                            down.consume()

                            drag(down.id) { change ->
                                val distPx = hypot(
                                    (change.position.x - lastScreenPos.x).toDouble(),
                                    (change.position.y - lastScreenPos.y).toDouble()
                                )
                                if (distPx >= 7.0) {
                                    lastScreenPos = change.position
                                    appendScreenPoint(change.position)
                                }
                                change.consume()
                            }
                        }
                    }
            )
        }

        // 3. Minimal Top Controls (Cancel + Drawing/Pan toggle)
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xCC090909))
                    .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(50))
                    .clickable { navController.popBackStack() }
                    .padding(horizontal = 16.dp, vertical = 9.dp)
            ) {
                Text(
                    text = "Cancel",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (isDrawingMode) Color.White else Color(0xCC090909))
                    .border(
                        1.dp,
                        if (isDrawingMode) Color.White else Color.White.copy(alpha = 0.25f),
                        RoundedCornerShape(50)
                    )
                    .clickable { isDrawingMode = !isDrawingMode }
                    .padding(horizontal = 16.dp, vertical = 9.dp)
            ) {
                Text(
                    text = if (isDrawingMode) "Drawing" else "Pan",
                    color = if (isDrawingMode) Color.Black else Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // 4. Minimal Bottom Controls (Undo, Clear, Done — no popup dialog)
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = {
                    if (undoHistory.isNotEmpty()) {
                        val previous = undoHistory.removeAt(undoHistory.lastIndex)
                        drawnPoints.clear()
                        drawnPoints.addAll(previous)
                    } else if (drawnPoints.isNotEmpty()) {
                        drawnPoints.removeAt(drawnPoints.lastIndex)
                    }
                    pushGeometryToMap(drawnPoints.toList())
                },
                enabled = drawnPoints.isNotEmpty() || undoHistory.isNotEmpty(),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xD9090909))
                    .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(50))
            ) {
                Text(
                    text = "Undo",
                    color = if (drawnPoints.isNotEmpty() || undoHistory.isNotEmpty()) Color.White else Color.Gray,
                    fontWeight = FontWeight.Medium
                )
            }

            TextButton(
                onClick = {
                    undoHistory.clear()
                    drawnPoints.clear()
                    pushGeometryToMap(emptyList())
                },
                enabled = drawnPoints.isNotEmpty(),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xD9090909))
                    .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(50))
            ) {
                Text(
                    text = "Clear",
                    color = if (drawnPoints.isNotEmpty()) Color.White else Color.Gray,
                    fontWeight = FontWeight.Medium
                )
            }

            Button(
                onClick = {
                    when (val result = GeofencePolygonUtils.validatePolygon(drawnPoints.toList())) {
                        is PolygonValidationResult.Valid -> {
                            if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !GeofenceManager.hasNotificationPermission(context)
                            ) {
                                pendingPolygon = result.closedPolygon
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                commitActivation(result.closedPolygon)
                            }
                        }

                        is PolygonValidationResult.Invalid -> {
                            Toast.makeText(context, result.reason, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                enabled = drawnPoints.size >= 3 && !isSaving,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                    disabledContainerColor = Color(0x66FFFFFF),
                    disabledContentColor = Color(0x99000000)
                ),
                modifier = Modifier
                    .weight(1.25f)
                    .height(52.dp)
            ) {
                Text(
                    text = if (isSaving) "..." else "DONE",
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
            }
        }
    }
}

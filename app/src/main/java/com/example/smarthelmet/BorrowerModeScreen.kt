package com.example.smarthelmet

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import com.example.smarthelmet.geofence.BorrowerGeofenceState
import com.example.smarthelmet.geofence.GeoPoint
import com.example.smarthelmet.geofence.GeofenceInsideStatus
import com.example.smarthelmet.geofence.GeofenceManager
import com.example.smarthelmet.geofence.GeofenceMapHelpers
import com.example.smarthelmet.geofence.GeofencePolygonUtils
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import kotlin.math.roundToInt

const val ROUTE_GEOFENCE_DRAWING = "geofence_drawing"

fun buildGeofenceDrawingRoute(name: String, speedLimitKmh: Int): String {
    val encodedName = Uri.encode(name.trim())
    return "$ROUTE_GEOFENCE_DRAWING?name=$encodedName&speedLimit=$speedLimitKmh"
}

@Composable
fun BorrowerModeScreen(
    navController: NavController,
    currentLatStr: String,
    currentLngStr: String
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by GeofenceManager.state.collectAsState()

    var borrowerName by rememberSaveable { mutableStateOf("") }
    var speedLimitText by rememberSaveable { mutableStateOf("") }
    var pendingRoute by remember { mutableStateOf<String?>(null) }

    val locationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted =
            result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            pendingRoute?.let { route ->
                pendingRoute = null
                navController.navigate(route)
            }
        } else {
            pendingRoute = null
            Toast.makeText(
                context,
                "Location permission is required.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(Unit) {
        val loaded = GeofenceManager.ensureLoaded(context)
        if (loaded.isActive && hasForegroundLocationPermission(context)) {
            LocationService.startGeofenceMonitoring(context)
        }
    }

    LaunchedEffect(state.isActive) {
        if (!state.isActive) {
            borrowerName = ""
            speedLimitText = ""
        }
    }

    if (state.isActive && state.polygon.isNotEmpty()) {
        ActiveBorrowerModeContent(
            state = state,
            currentLatStr = currentLatStr,
            currentLngStr = currentLngStr,
            onEndBorrowerMode = {
                scope.launch {
                    GeofenceManager.endBorrowerMode(context)
                    LocationService.stopGeofenceMonitoring(context)
                }
            }
        )
    } else {
        InactiveBorrowerModeContent(
            borrowerName = borrowerName,
            onBorrowerNameChange = { borrowerName = it },
            speedLimitText = speedLimitText,
            onSpeedLimitChange = { input ->
                speedLimitText = input.filter { it.isDigit() }.take(3)
            },
            currentLatStr = currentLatStr,
            currentLngStr = currentLngStr,
            onLendMyBike = {
                val cleanName = borrowerName.trim()
                val speed = speedLimitText.toIntOrNull()
                when {
                    cleanName.isEmpty() -> {
                        Toast.makeText(context, "Enter the borrower's name.", Toast.LENGTH_SHORT).show()
                    }
                    speed == null || speed <= 0 -> {
                        Toast.makeText(context, "Enter a valid speed limit.", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val route = buildGeofenceDrawingRoute(cleanName, speed)
                        if (hasForegroundLocationPermission(context)) {
                            navController.navigate(route)
                        } else {
                            pendingRoute = route
                            locationLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    }
                }
            }
        )
    }
}

@Composable
private fun InactiveBorrowerModeContent(
    borrowerName: String,
    onBorrowerNameChange: (String) -> Unit,
    speedLimitText: String,
    onSpeedLimitChange: (String) -> Unit,
    currentLatStr: String,
    currentLngStr: String,
    onLendMyBike: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    MapLibre.getInstance(context)

    val initialLat = currentLatStr.toDoubleOrNull() ?: 12.9716
    val initialLng = currentLngStr.toDoubleOrNull() ?: 77.5946
    val hasLiveFix = currentLatStr.toDoubleOrNull() != null && currentLngStr.toDoubleOrNull() != null

    val mapView = remember {
        val options = MapLibreMapOptions.createFromAttributes(context).apply {
            camera(
                CameraPosition.Builder()
                    .target(LatLng(initialLat, initialLng))
                    .zoom(if (hasLiveFix) 15.0 else 13.0)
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

    Box(modifier = Modifier.fillMaxSize()) {
        // Full-screen live map behind the bottom panel (matching Live Data tab)
        AndroidView(
            factory = {
                mapView.apply {
                    getMapAsync { map ->
                        map.uiSettings.isRotateGesturesEnabled = false
                        map.uiSettings.isTiltGesturesEnabled = false
                        map.uiSettings.isCompassEnabled = false
                        map.setStyle(GeofenceMapHelpers.MAP_STYLE_URL) { style ->
                            if (hasForegroundLocationPermission(context)) {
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

        // Bottom rounded dark panel matching TelemetryScreen (Live Data tab)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    color = Color(0xFF090909).copy(alpha = 0.95f),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
                )
                .imePadding()
                .padding(
                    start = 24.dp,
                    end = 24.dp,
                    top = 20.dp,
                    bottom = 110.dp
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Adjacent Name (left) and Speed Limit (right) inputs on the same line
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = borrowerName,
                    onValueChange = onBorrowerNameChange,
                    label = { Text("Name", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = borrowTextFieldColors(),
                    modifier = Modifier.weight(1f)
                )

                OutlinedTextField(
                    value = speedLimitText,
                    onValueChange = onSpeedLimitChange,
                    label = { Text("Speed Limit", fontSize = 12.sp) },
                    suffix = { Text("km/h", color = Color(0xFF9E9E9E), fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp),
                    colors = borrowTextFieldColors(),
                    modifier = Modifier.weight(1f)
                )
            }

            // Primary pill button matching Live Data START RIDE
            Button(
                onClick = onLendMyBike,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
            ) {
                Text(
                    text = "LEND MY BIKE",
                    color = Color.Black,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    letterSpacing = 1.sp
                )
            }
        }
    }
}

@Composable
private fun ActiveBorrowerModeContent(
    state: BorrowerGeofenceState,
    currentLatStr: String,
    currentLngStr: String,
    onEndBorrowerMode: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    MapLibre.getInstance(context)

    val displayLat = state.lastLat ?: currentLatStr.toDoubleOrNull()
    val displayLng = state.lastLng ?: currentLngStr.toDoubleOrNull()
    val isOutside = state.insideStatus == GeofenceInsideStatus.OUTSIDE
    val isSpeedExceeded = state.isSpeedExceeded
    val speedLimit = state.speedLimitKmh

    var mapInstance by remember { mutableStateOf<MapLibreMap?>(null) }

    val mapView = remember {
        val center = GeofencePolygonUtils.computeCentroid(state.polygon)
            ?: GeoPoint(12.9716, 77.5946)
        val options = MapLibreMapOptions.createFromAttributes(context).apply {
            camera(
                CameraPosition.Builder()
                    .target(LatLng(center.latitude, center.longitude))
                    .zoom(14.5)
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

    LaunchedEffect(mapInstance, state.polygon, displayLat, displayLng) {
        mapInstance?.getStyle { style ->
            GeofenceMapHelpers.updateGeofenceGeometry(style, state.polygon)
            GeofenceMapHelpers.updateBikeMarker(style, displayLat, displayLng)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Geofence map (always highlighted with black dotted border)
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
                                includeBikeMarker = true
                            )
                            GeofenceMapHelpers.updateGeofenceGeometry(style, state.polygon)
                            GeofenceMapHelpers.updateBikeMarker(style, displayLat, displayLng)

                            val extra = if (displayLat != null && displayLng != null) {
                                GeoPoint(displayLat, displayLng)
                            } else {
                                null
                            }
                            GeofenceMapHelpers.buildBounds(state.polygon, extra)?.let { bounds ->
                                try {
                                    map.animateCamera(
                                        CameraUpdateFactory.newLatLngBounds(bounds, 96),
                                        400
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Minimal bottom panel: ONLY borrower name, speed limit, and End button.
        // Name highlights in red if the borrower is outside the geofence.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    color = Color(0xFF090909).copy(alpha = 0.95f),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
                )
                .padding(
                    start = 24.dp,
                    end = 24.dp,
                    top = 22.dp,
                    bottom = 110.dp
                ),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isOutside) "OUTSIDE GEOFENCE" else if (isSpeedExceeded) "SPEED EXCEEDED" else "BORROWER",
                        color = if (isOutside || isSpeedExceeded) Color(0xFFFF5449) else Color(0xFF9E9E9E),
                        fontSize = 11.sp,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = state.borrowerName.ifBlank { "--" },
                        color = if (isOutside || isSpeedExceeded) Color(0xFFFF5449) else Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = if (isSpeedExceeded) "SPEED EXCEEDED" else "SPEED LIMIT",
                        color = if (isSpeedExceeded) Color(0xFFFF5449) else Color(0xFF9E9E9E),
                        fontSize = 11.sp,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (speedLimit > 0) "$speedLimit km/h" else "--",
                        color = if (isSpeedExceeded) Color(0xFFFF5449) else Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            SlideToEndButton(
                onEnd = onEndBorrowerMode
            )
        }
    }
}

@Composable
fun SlideToEndButton(
    onEnd: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .background(
                Color(0xFF0F1720),
                RoundedCornerShape(50)
            )
            .border(
                1.dp,
                Color.White.copy(alpha = 0.1f),
                RoundedCornerShape(50)
            )
    ) {
        val maxDrag = with(LocalDensity.current) {
            (maxWidth - 64.dp).toPx()
        }
        var offsetX by remember { mutableFloatStateOf(0f) }
        var isTriggered by remember { mutableStateOf(false) }

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Slide to end borrower mode",
                color = Color.White.copy(alpha = 0.9f),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Box(
            modifier = Modifier
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                .padding(4.dp)
                .size(56.dp)
                .background(
                    Color.White,
                    RoundedCornerShape(50)
                )
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (offsetX < maxDrag * 0.8f) {
                                offsetX = 0f
                            } else if (!isTriggered) {
                                isTriggered = true
                                offsetX = maxDrag
                                onEnd()
                            }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            if (!isTriggered) {
                                offsetX = (offsetX + dragAmount).coerceIn(0f, maxDrag)
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.ArrowForward,
                contentDescription = "Slide Arrow",
                tint = Color.Black,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun borrowTextFieldColors() = TextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    focusedContainerColor = Color(0xFF1A1A1A),
    unfocusedContainerColor = Color(0xFF1A1A1A),
    focusedIndicatorColor = Color.White,
    unfocusedIndicatorColor = Color(0xFF3A3A3A),
    focusedLabelColor = Color.White,
    unfocusedLabelColor = Color(0xFF9E9E9E),
    cursorColor = Color.White
)

private fun hasForegroundLocationPermission(context: android.content.Context): Boolean {
    val fine = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_COARSE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    return fine || coarse
}

package com.example.smarthelmet

import android.Manifest
import android.app.Activity
import android.net.Uri
import android.provider.Settings
import androidx.core.app.ActivityCompat
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.smarthelmet.database.RideDatabase
import com.example.smarthelmet.database.RideEntity
import com.example.smarthelmet.database.TelemetryPoint
import com.example.smarthelmet.navigation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

@Composable
fun TelemetryScreen() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val dao = remember { RideDatabase.getDatabase(context).rideDao() }
    var service by remember { mutableStateOf<LocationService?>(null) }
    var search by rememberSaveable { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<RideEntity>>(emptyList()) }
    var historyError by remember { mutableStateOf(false) }
    var selectedRide by remember { mutableStateOf<RideEntity?>(null) }
    var scrubbed by remember { mutableStateOf<TelemetryPoint?>(null) }
    var nameRide by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }

    var stopControl by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf(MapCamera.FOLLOW) }
    var cameraRequest by remember { mutableIntStateOf(0) }
    var topInset by remember { mutableIntStateOf(0) }
    var bottomInset by remember { mutableIntStateOf(0) }
    fun center() { camera = MapCamera.FOLLOW; cameraRequest++ }

    DisposableEffect(context, owner) {
        val intent = Intent(context, LocationService::class.java)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName?, binder: IBinder?) {
                service = (binder as? LocationService.LocalBinder)?.getService()
                service?.setPreviewVisible(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            }
            override fun onServiceDisconnected(component: ComponentName?) { service = null }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) service?.setPreviewVisible(true)
            if (event == Lifecycle.Event.ON_STOP) service?.setPreviewVisible(false)
        }
        owner.lifecycle.addObserver(observer)
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose {
            service?.setPreviewVisible(false)
            owner.lifecycle.removeObserver(observer)
            if (bound) context.unbindService(connection)
        }
    }

    val state by service?.navigation?.state?.collectAsState() ?: remember { mutableStateOf<NavigationState>(NavigationState.Idle) }
    val tracking by service?.isTracking?.collectAsState() ?: remember { mutableStateOf(false) }
    val location by service?.phoneLocation?.collectAsState() ?: remember { mutableStateOf<android.location.Location?>(null) }
    val fix = location?.toNavigationFix()
    val raw by service?.routePoints?.collectAsState() ?: remember { mutableStateOf(emptyList()) }
    val matched by service?.matchedRoutePoints?.collectAsState() ?: remember { mutableStateOf(emptyList()) }
    val distance by service?.rideDistance?.collectAsState() ?: remember { mutableFloatStateOf(0f) }
    val speed by service?.maxSpeed?.collectAsState() ?: remember { mutableFloatStateOf(0f) }
    val rideStart by service?.rideStartTime?.collectAsState() ?: remember { mutableLongStateOf(0L) }
    val muted by service?.voice?.muted?.collectAsState() ?: remember { mutableStateOf(false) }
    val piVoiceStatus by service?.voice?.status?.collectAsState()
        ?: remember { mutableStateOf(PiVoiceStatus.IDLE) }
    var showPiVoiceSetup by rememberSaveable { mutableStateOf(false) }
    var bluetoothAsked by rememberSaveable { mutableStateOf(false) }
    var bluetoothGranted by remember { mutableStateOf(HelmetBluetoothManager.hasBluetoothConnectPermission(context)) }
    val bluetoothPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        bluetoothAsked = true
        bluetoothGranted = HelmetBluetoothManager.hasBluetoothConnectPermission(context)
    }
    val saveStatus by service?.rideSave?.collectAsState() ?: remember { mutableStateOf(LocationService.RideSave.READY) }
    val saving = saveStatus == LocationService.RideSave.SAVING
    LaunchedEffect(saveStatus) {
        if (saveStatus == LocationService.RideSave.SAVED) {
            nameRide = false
            name = ""
        }
    }
    val destination = state.destination()
    val active = state as? NavigationState.Active
    var elapsedMinutes by remember { mutableLongStateOf(0L) }
    val time = "%02d:%02d".format(elapsedMinutes / 60, elapsedMinutes % 60)
    LaunchedEffect(rideStart, tracking) {
        while (tracking && rideStart > 0) {
            elapsedMinutes = ((System.currentTimeMillis() - rideStart) / 60_000L).coerceAtLeast(0)
            delay(1_000)
        }
        elapsedMinutes = 0
    }

    fun hasLocation() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    var permitted by remember { mutableStateOf(hasLocation()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permitted = hasLocation()
        service?.setPreviewVisible(true)
        if (!permitted) message("Allow location to preview routes and track rides.")
    }
    fun requestLocation() = permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    var notificationAsked by rememberSaveable { mutableStateOf(false) }

    fun startRide() {
        if (!hasLocation()) { requestLocation(); return }
        val locationService = service ?: return
        val problem = locationService.navigation.startProblem(locationService.currentFix())
        if (problem != null) { message(problem); return }
        if (!locationService.startTracking()) { message("Could not start ride tracking."); return }
        center()
        if (Build.VERSION.SDK_INT >= 33 && destination != null && !notificationAsked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun stopRide() {
        if (distance >= 0.1f) {
            nameRide = true
        } else {
            service?.stopTracking()
            message("Ride discarded: Less than 100 m")
        }
    }

    fun refreshHistory() {
        historyOpen = true
        historyError = false
        scope.launch {
            try { history = dao.getAllRides() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { historyError = true }
        }
    }

    LaunchedEffect(state::class) {
        when (state) {
            is NavigationState.Preview, is NavigationState.WaitingForFix, is NavigationState.Planning -> camera = MapCamera.OVERVIEW
            is NavigationState.Active -> { search = false; center() }
            else -> Unit
        }
    }
    val editingAllowed = !tracking && (
        fix?.takeIf { it.usable(SystemClock.elapsedRealtime()) }?.speed ?: 0f
    ) < 3f
    LaunchedEffect(editingAllowed) { if (!editingAllowed) search = false }

    fun select(place: Destination) {
        if (!editingAllowed) return
        search = false
        camera = MapCamera.OVERVIEW
        service?.let { it.navigation.plan(place, it.currentFix()) }
    }

    Box(Modifier.fillMaxSize().background(NavSurface)) {
        NavigationMap(location, state, raw, matched, selectedRide,
            scrubbed?.let { p -> p.lat?.let { lat -> p.lng?.let { Coordinate.create(lat, it) } } },
            camera, cameraRequest, bottomInset, topInset, { camera = MapCamera.EXPLORE }) { pin ->
            if (selectedRide == null && editingAllowed) select(Destination("Dropped pin", coordinateLabel(pin), pin))
        }
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().displayCutoutPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp).onSizeChanged { topInset = it.height },
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NavIcon(
                    if (selectedRide == null) Icons.Default.Menu else Icons.AutoMirrored.Filled.ArrowBack,
                    if (selectedRide == null) "Ride history" else "Back to Live Data"
                ) {
                    if (selectedRide == null) refreshHistory()
                    else { selectedRide = null; scrubbed = null; center() }
                }
                if (selectedRide == null && !tracking) {
                    DestinationPill(destination, editingAllowed && service != null, { search = true }, Modifier.weight(1f))
                } else if (active != null && selectedRide == null) {
                    NavIcon(if (muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                        if (muted) "Unmute directions" else "Mute directions") { service?.voice?.toggleMute() }
                    NavIcon(Icons.Default.Map, "Route overview") { camera = MapCamera.OVERVIEW; cameraRequest++ }
                    NavIcon(Icons.Default.Close, "End navigation") { service?.navigation?.end(); center() }
                }
            }
            AnimatedVisibility(active != null && selectedRide == null) {
                active?.let { ManeuverCard(it, muted, piVoiceStatus) }
            }
            if (!permitted && selectedRide == null) {
                Surface(shape = RoundedCornerShape(20.dp), color = NavSurface) {
                    TextButton(onClick = ::requestLocation) { Text("Enable phone location", color = NavAccent) }
                }
            }
        }

        if (selectedRide == null) {
            Box(Modifier.align(Alignment.CenterEnd).padding(end = 16.dp)) {
                NavIcon(Icons.Default.MyLocation, "Follow phone location", highlighted = camera == MapCamera.FOLLOW) {
                    if (hasLocation()) center() else requestLocation()
                }
            }
        }

        val density = LocalDensity.current
        val navBar = WindowInsets.navigationBars.getBottom(density)
        val chrome = with(density) { 76.dp.roundToPx() } + navBar
        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { bottomInset = it.height },
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = NavSurface
        ) {
            Column(
                Modifier.padding(horizontal = 16.dp).padding(top = 16.dp, bottom = with(density) { chrome.toDp() }),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val previousRide = selectedRide
                if (previousRide != null) {
                    Text(previousRide.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 19.sp)
                    SpeedTimeGraph(previousRide.speedHistory, previousRide.startTime, Modifier.fillMaxWidth()) { scrubbed = it }
                } else {
                    when (val item = state) {
                        is NavigationState.Preview -> {
                            RoutePreview(item.plan, { service?.navigation?.choose(it) },
                                { service?.navigation?.end(); center() })
                            TextButton(onClick = {
                                bluetoothGranted = HelmetBluetoothManager.hasBluetoothConnectPermission(context)
                                showPiVoiceSetup = true
                            }) {
                                Icon(Icons.Default.Bluetooth, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Raspberry Pi audio")
                            }
                        }
                        is NavigationState.WaitingForFix -> PlanStatus(item.destination, "Waiting for accurate phone GPS",
                            clear = { service?.navigation?.end(); center() })
                        is NavigationState.Planning -> PlanStatus(item.destination, "Calculating road route…",
                            clear = { service?.navigation?.end(); center() }, loading = true)
                        is NavigationState.PlanError -> PlanStatus(item.destination, item.message,
                            clear = { service?.navigation?.end(); center() }, retry = {
                                service?.let { it.navigation.plan(item.destination, it.currentFix()) }
                            })
                        is NavigationState.Active -> if (item.status == NavigationState.Status.GUIDING) {
                            item.progress?.let { NavigationSummary(it) }
                        }
                        is NavigationState.Arrived -> {
                            Text("Arrived", color = NavAccent, fontSize = 21.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            Text(item.plan.destination.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = ::stopRide) { Text("End ride") }
                                TextButton(onClick = { service?.navigation?.end(); center() }) { Text("Continue ride") }
                            }
                        }
                        NavigationState.Idle -> Unit
                    }
                    if (state !is NavigationState.Preview || tracking) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            RideNumber("Distance ridden", "%.2f".format(distance), "km")
                            RideNumber("Ride time", time, "hr:min")
                            RideNumber("Top speed", "%.1f".format(speed), "km/h")
                        }
                    }
                    if (tracking && state !is NavigationState.Arrived) {
                        key(stopControl) { SlideToStopButton(onStop = ::stopRide) }
                    } else if (!tracking) {
                        Button(onClick = ::startRide,
                            enabled = service != null && (state == NavigationState.Idle || state is NavigationState.Preview),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = NavSurface),
                            modifier = Modifier.fillMaxWidth().height(56.dp)) {
                            Text("START RIDE", fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
                        }
                    }
                }
            }
        }
    }

    if (search) DestinationSearch(fix, { search = false }, ::select)

    if (showPiVoiceSetup) {
        val canRequest = !bluetoothGranted && Build.VERSION.SDK_INT >= 31
        val activity = context as? Activity
        val shouldOpenAppSettings = canRequest && bluetoothAsked && activity?.let {
            !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.BLUETOOTH_CONNECT)
        } == true
        val action = when {
            shouldOpenAppSettings -> "App settings"
            canRequest -> "Allow Bluetooth"
            else -> "Bluetooth settings"
        }
        AlertDialog(
            onDismissRequest = { showPiVoiceSetup = false },
            title = { Text("Raspberry Pi audio") },
            text = {
                Text("Pair the SmartHelmet Raspberry Pi and start its voice receiver. During a guided ride, the Pi speaks through its connected speaker.")
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        shouldOpenAppSettings -> {
                            showPiVoiceSetup = false
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)))
                        }
                        canRequest -> bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        else -> {
                            showPiVoiceSetup = false
                            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                        }
                    }
                }) { Text(action) }
            },
            dismissButton = { TextButton(onClick = { showPiVoiceSetup = false }) { Text("Done") } }
        )
    }

    if (nameRide) {
        AlertDialog(onDismissRequest = { if (!saving) { nameRide = false; stopControl++ } },
            title = { Text("Name your ride") },
            text = {
                Column {
                    OutlinedTextField(name, { name = it.take(80) }, label = { Text("Ride name") },
                        placeholder = { Text("Morning commute") }, singleLine = true, enabled = !saving)
                    if (saveStatus == LocationService.RideSave.FAILED) Text("Could not save the ride. Try again.", color = NavWarning)
                }
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    service?.saveRide(name.trim().ifBlank { "Unnamed Ride" })
                }) { Text(if (saving) "Saving…" else "Save ride") }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { nameRide = false; stopControl++ }) { Text("Back") }
            })
    }

    if (historyOpen) {
        AlertDialog(onDismissRequest = { historyOpen = false }, title = { Text("Ride history") },
            text = {
                if (historyError) Text("Ride history is unavailable.")
                else if (history.isEmpty()) Text("No rides saved.")
                else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(history, key = { it.id }) { ride ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable {
                                selectedRide = ride; scrubbed = null; historyOpen = false
                            }.padding(vertical = 12.dp)) {
                                Text(ride.name, fontWeight = FontWeight.SemiBold)
                                Text("${DateFormat.getDateInstance().format(Date(ride.startTime))} · %.2f km".format(ride.distanceKm),
                                    color = NavMuted, fontSize = 13.sp)
                            }
                            IconButton(onClick = {
                                scope.launch {
                                    try { dao.deleteRideById(ride.id); history = dao.getAllRides() }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { historyError = true }
                                }
                            }) { Icon(Icons.Default.Delete, "Delete ${ride.name}") }
                        }
                        HorizontalDivider()
                    }
                }
            }, confirmButton = { TextButton(onClick = { historyOpen = false }) { Text("Close") } })
    }
}

@Composable
private fun NavIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
    highlighted: Boolean = false, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = Modifier.size(54.dp), shape = CircleShape,
        color = NavSurface, contentColor = if (highlighted) NavAccent else Color.White, shadowElevation = 3.dp) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(23.dp)) }
    }
}

@Composable
private fun ManeuverCard(active: NavigationState.Active, muted: Boolean, voiceStatus: PiVoiceStatus) {
    val progress = active.progress
    val guiding = active.status == NavigationState.Status.GUIDING && progress != null
    val next = progress?.next
    val label = when (active.status) {
        NavigationState.Status.GUIDING -> next?.instruction.orEmpty()
        NavigationState.Status.LOCATING -> "Waiting for accurate GPS"
        NavigationState.Status.CHECKING_ROUTE -> "Checking your position"
        NavigationState.Status.REROUTING -> "Recalculating route…"
        NavigationState.Status.REROUTE_FAILED -> "Route unavailable · retrying when possible"
    }
    Surface(color = NavSurface, shape = RoundedCornerShape(24.dp), shadowElevation = 4.dp) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val icon = if (!guiding) Icons.Default.GpsNotFixed else when (next?.direction) {
                    Direction.LEFT -> Icons.Default.TurnLeft
                    Direction.RIGHT -> Icons.Default.TurnRight
                    Direction.ROUNDABOUT -> Icons.Default.RoundaboutRight
                    Direction.U_TURN -> Icons.Default.UTurnLeft
                    Direction.ARRIVAL -> Icons.Default.Place
                    else -> Icons.Default.Straight
                }
                Icon(icon, null, Modifier.size(38.dp), tint = if (guiding) NavAccent else NavWarning)
                Column(Modifier.weight(1f)) {
                    if (guiding && progress != null) {
                        Text(distanceLabel(progress.nextDistance), color = Color.White,
                            style = TextStyle(fontSize = 31.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"))
                    }
                    Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            val following = progress?.following
            if (guiding && next != null && following != null && following.atMeters - next.atMeters in 12.0..140.0) {
                Text("Then ${following.instruction.replaceFirstChar { it.lowercase() }}",
                    color = NavMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (active.status == NavigationState.Status.REROUTING) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (muted) "Voice muted" else voiceStatus.label,
                color = if (muted || voiceStatus == PiVoiceStatus.READY) NavMuted else NavWarning, fontSize = 12.sp)
        }
    }
}

@Composable
private fun RoutePreview(plan: RoutePlan, choose: (Int) -> Unit, clear: () -> Unit) {
    PlanStatus(plan.destination, "${distanceLabel(plan.route.distance)} · ${durationLabel(plan.route.duration)} est. · Driving", clear)
    if (plan.routes.size > 1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            plan.routes.forEachIndexed { i, route ->
                FilterChip(selected = i == plan.selected, onClick = { choose(i) }, modifier = Modifier.weight(1f),
                    label = { Text(if (i == 0) "Route 1" else "Route ${i + 1} · ${durationLabel(route.duration)}",
                        maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
        }
    }
}

@Composable
private fun PlanStatus(place: Destination, detail: String, clear: () -> Unit,
    loading: Boolean = false, retry: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(place.name, fontSize = 19.sp, color = Color.White, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(place.address.ifBlank { coordinateLabel(place.coordinate) },
                color = NavMuted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, color = if (retry != null) NavWarning else NavAccent, fontSize = 14.sp)
        }
        IconButton(onClick = clear) { Icon(Icons.Default.Close, "Clear destination", tint = Color.White) }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (retry != null) TextButton(onClick = retry) { Text("Retry route") }
}

@Composable
private fun NavigationSummary(progress: Progress) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        RideNumber("Arrive around", DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(progress.etaMs)), "", accent = true)
        RideNumber("Time left", durationLabel(progress.seconds), "", accent = true)
        RideNumber("Distance left", distanceLabel(progress.remaining), "", accent = true)
    }
    HorizontalDivider(color = NavElevated)
}

@Composable
private fun RideNumber(label: String, number: String, unit: String, accent: Boolean = false) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, color = NavMuted, fontSize = 11.sp, maxLines = 1)
        Text(number, color = if (accent) NavAccent else Color.White, maxLines = 1,
            style = TextStyle(fontSize = if (accent) 19.sp else 23.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"))
        if (unit.isNotEmpty()) Text(unit, color = NavAccent, fontSize = 11.sp)
    }
}

fun speedGradientFeatureCollection(
    points: List<TelemetryPoint>
): FeatureCollection {

    if (points.size < 2) {
        return FeatureCollection.fromFeatures(
            emptyList()
        )
    }

    val features =
        mutableListOf<Feature>()

    for (i in 0 until points.size - 1) {

        val a = points[i]
        val b = points[i + 1]

        val segment =
            LineString.fromLngLats(
                listOf(
                    Point.fromLngLat(
                        a.lng!!,
                        a.lat!!
                    ),
                    Point.fromLngLat(
                        b.lng!!,
                        b.lat!!
                    )
                )
            )

        val feature =
            Feature.fromGeometry(
                segment
            )

        feature.addNumberProperty(
            "speed",
            b.speedKmh
        )

        features.add(feature)
    }

    return FeatureCollection.fromFeatures(
        features
    )
}

@Composable
fun SlideToStopButton(
    onStop: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .semantics {
                customActions = listOf(CustomAccessibilityAction("Stop ride") {
                    onStop()
                    true
                })
            }
            .background(
                Color(0xFF0F1720),
                RoundedCornerShape(50)
            )
            .border(
                1.dp,
                Color.White.copy(
                    alpha = 0.1f
                ),
                RoundedCornerShape(50)
            )
    ) {

        val maxDrag =
            with(LocalDensity.current) {
                (maxWidth - 64.dp).toPx()
            }

        var offsetX by remember {
            mutableFloatStateOf(0f)
        }

        var isTriggered by remember {
            mutableStateOf(false)
        }

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment =
                Alignment.Center
        ) {

            Text(
                text = "Slide to stop",
                color =
                    Color.White.copy(
                        alpha = 0.9f
                    ),
                fontSize = 16.sp,
                fontWeight =
                    FontWeight.Medium
            )
        }

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        offsetX.roundToInt(),
                        0
                    )
                }
                .padding(4.dp)
                .size(56.dp)
                .background(
                    Color.White,
                    RoundedCornerShape(50)
                )
                .pointerInput(Unit) {

                    detectHorizontalDragGestures(

                        onDragEnd = {

                            if (
                                offsetX <
                                maxDrag * 0.8f
                            ) {
                                offsetX = 0f

                            } else if (
                                !isTriggered
                            ) {
                                isTriggered = true
                                offsetX = maxDrag
                                onStop()
                            }
                        },

                        onHorizontalDrag = {
                                change,
                                dragAmount ->

                            change.consume()

                            if (!isTriggered) {
                                offsetX =
                                    (
                                            offsetX +
                                                    dragAmount
                                            )
                                        .coerceIn(
                                            0f,
                                            maxDrag
                                        )
                            }
                        }
                    )
                },
            contentAlignment =
                Alignment.Center
        ) {

            Icon(
                imageVector =
                    Icons.Default.ArrowForward,
                contentDescription =
                    "Slide Arrow",
                tint = Color.Black,
                modifier =
                    Modifier.size(24.dp)
            )
        }
    }
}

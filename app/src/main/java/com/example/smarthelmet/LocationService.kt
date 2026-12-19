package com.example.smarthelmet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.smarthelmet.database.RideDatabase
import com.example.smarthelmet.database.RideEntity
import com.example.smarthelmet.database.TelemetryPoint
import com.example.smarthelmet.geofence.GeofenceManager
import com.example.smarthelmet.navigation.Fix
import com.example.smarthelmet.navigation.NavigationSession
import com.example.smarthelmet.navigation.NavigationState
import com.example.smarthelmet.navigation.OsrmRouter
import com.example.smarthelmet.navigation.RoutingProvider
import com.example.smarthelmet.navigation.VoiceGuidance
import com.example.smarthelmet.navigation.destination
import com.example.smarthelmet.navigation.distanceLabel
import com.example.smarthelmet.navigation.providerUrl
import com.example.smarthelmet.navigation.requestJson
import com.example.smarthelmet.navigation.toNavigationFix
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.geojson.Point
import kotlin.math.abs

class LocationService : Service() {

    private val binder = LocalBinder()

    private val mainScope =
        CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    private val serviceScope =
        CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var geofenceLocationCallback: LocationCallback

    /*
     * Destination navigation & live phone location state.
     */
    private val mutableLocation = MutableStateFlow<Location?>(null)
    val phoneLocation: StateFlow<Location?> = mutableLocation

    private val voiceLifecycle = lazy { VoiceGuidance(applicationContext) }
    val voice by voiceLifecycle

    val navigation by lazy {
        NavigationSession(
            mainScope,
            routingProviderForTest ?: OsrmRouter(),
            SystemClock::elapsedRealtime,
            System::currentTimeMillis,
            { voice.speak(it) },
            { voice.stop() }
        )
    }

    private var previewVisible = false
    private var requestingLocation = false

    fun setPreviewVisible(visible: Boolean) {
        previewVisible = visible
        updateLocationSubscription()
    }

    @SuppressLint("MissingPermission")
    private fun updateLocationSubscription(): Boolean {
        val shouldRequest = (previewVisible || _isTracking.value) && hasLocationPermission()
        if (shouldRequest == requestingLocation) return shouldRequest
        if (!shouldRequest) {
            val locationOverride = locationUpdatesForTest
            if (locationOverride == null) {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            } else {
                locationOverride(null)
            }
            requestingLocation = false
            mutableLocation.value = null
            return false
        }
        requestingLocation = true
        locationUpdatesForTest?.let { feed ->
            feed(locationCallback)
            return true
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(500L)
            .setMaxUpdateAgeMillis(3_000L)
            .build()
        fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            .addOnFailureListener {
                if (requestingLocation) {
                    requestingLocation = false
                    mutableLocation.value = null
                }
            }
        return true
    }

    fun currentFix(): Fix? = phoneLocation.value?.toNavigationFix()

    enum class RideSave { READY, SAVING, SAVED, FAILED }

    private val mutableRideSave = MutableStateFlow(RideSave.READY)
    val rideSave: StateFlow<RideSave> = mutableRideSave

    fun saveRide(name: String) {
        if (!_isTracking.value || mutableRideSave.value == RideSave.SAVING) return
        val snapshot = rideSnapshot(name)
        mutableRideSave.value = RideSave.SAVING
        mainScope.launch {
            try {
                RideDatabase.getDatabase(applicationContext).rideDao().insertRide(snapshot)
                mutableRideSave.value = RideSave.SAVED
                stopTracking()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableRideSave.value = RideSave.FAILED
            }
        }
    }

    private fun rideSnapshot(name: String): RideEntity = RideEntity(
        name = name,
        startTime = rideStartTime.value,
        durationMs = (System.currentTimeMillis() - rideStartTime.value).coerceAtLeast(0),
        distanceKm = rideDistance.value,
        maxSpeedKmh = maxSpeed.value,
        rawRoutePoints = routePoints.value,
        matchedRoutePoints = matchedRoutePoints.value,
        speedHistory = speedHistory.value
    )

    /*
     * Borrower Mode geofence monitoring state.
     */
    private val _isGeofenceMonitoring = MutableStateFlow(false)
    val isGeofenceMonitoring: StateFlow<Boolean> = _isGeofenceMonitoring

    private var snapJob: Job? = null
    private var lastMatchedInput: List<Point>? = null

    /*
     * Route data.
     */
    private val _routePoints = MutableStateFlow<List<Point>>(emptyList())
    val routePoints: StateFlow<List<Point>> = _routePoints

    private val _matchedRoutePoints = MutableStateFlow<List<Point>>(emptyList())
    val matchedRoutePoints: StateFlow<List<Point>> = _matchedRoutePoints

    /*
     * Ride state.
     */
    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking

    private val _rideDistance = MutableStateFlow(0f)
    val rideDistance: StateFlow<Float> = _rideDistance

    private val _maxSpeed = MutableStateFlow(0f)
    val maxSpeed: StateFlow<Float> = _maxSpeed

    private val _rideStartTime = MutableStateFlow(0L)
    val rideStartTime: StateFlow<Long> = _rideStartTime

    private val _speedHistory = MutableStateFlow<List<TelemetryPoint>>(emptyList())
    val speedHistory: StateFlow<List<TelemetryPoint>> = _speedHistory

    /*
     * Sampling & Bluetooth timing.
     */
    private var lastSpeedSampleTime = 0L
    private var lastSampledSpeedKmh = -1f

    /*
     * Phone location is sent to the Raspberry Pi hub approximately once per second.
     */
    private var lastLocationSendTime = 0L

    inner class LocalBinder : Binder() {
        fun getService(): LocationService = this@LocationService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()

        fusedLocationClient =
            LocationServices.getFusedLocationProviderClient(this)

        geofenceLocationCallback =
            object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    if (!_isGeofenceMonitoring.value || !GeofenceManager.isActive()) {
                        return
                    }

                    val location = result.lastLocation ?: return
                    val accuracy = if (location.hasAccuracy()) location.accuracy else null
                    val speedMps = if (location.hasSpeed()) location.speed else null
                    val speedKmh = speedMps?.let { it * 3.6f }

                    GeofenceManager.onLocationUpdate(
                        context = this@LocationService,
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracyMeters = accuracy,
                        isSimulated = false,
                        speedKmh = speedKmh
                    )
                }
            }

        locationCallback =
            object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    val location = result.lastLocation ?: return
                    val fix = location.toNavigationFix() ?: return
                    mutableLocation.value = location

                    if (!_isTracking.value ||
                        SystemClock.elapsedRealtime() - fix.elapsedMs !in 0..8_000L
                    ) {
                        return
                    }

                    /*
                     * Ignore poor-quality GPS fixes.
                     */
                    if (location.hasAccuracy() && location.accuracy > 15f) {
                        return
                    }

                    /*
                     * Current speed (km/h) for ride analytics only — NOT sent over SPP.
                     */
                    var currentSpeedKmh = location.speed * 3.6f
                    if (currentSpeedKmh < 4.0f) {
                        currentSpeedKmh = 0f
                    }

                    if (currentSpeedKmh > _maxSpeed.value) {
                        _maxSpeed.value = currentSpeedKmh
                    }

                    val currentTime = System.currentTimeMillis()

                    /*
                     * Speed history sampling (first sample, >=5s, or >=5 km/h delta).
                     */
                    val timeSinceLastSample = currentTime - lastSpeedSampleTime
                    val speedDelta = abs(currentSpeedKmh - lastSampledSpeedKmh)

                    if (
                        lastSampledSpeedKmh < 0f ||
                        timeSinceLastSample >= 5000L ||
                        speedDelta >= 5f
                    ) {
                        val elapsedSec = ((currentTime - _rideStartTime.value) / 1000L).toInt()

                        _speedHistory.value =
                            _speedHistory.value +
                                TelemetryPoint(
                                    timeSec = elapsedSec,
                                    speedKmh = currentSpeedKmh,
                                    lat = location.latitude,
                                    lng = location.longitude
                                )

                        lastSpeedSampleTime = currentTime
                        lastSampledSpeedKmh = currentSpeedKmh
                    }

                    /*
                     * --------------------------------------------------------
                     * BLUETOOTH PHONE LOCATION (RASPBERRY PI SPP)
                     * --------------------------------------------------------
                     *
                     * Send ONLY:
                     *
                     * LOC:12.971600,77.594600\n
                     *
                     * Routed through the shared HelmetBluetoothManager SPP socket.
                     */
                    val timeSinceLastLocationSend = currentTime - lastLocationSendTime
                    if (timeSinceLastLocationSend >= 1000L) {
                        val locationMessage =
                            "LOC:${location.latitude},${location.longitude}\n"

                        sendTelemetryToHelmet(
                            locationMessage,
                            "location ${location.latitude},${location.longitude}"
                        )

                        lastLocationSendTime = currentTime
                    }

                    /*
                     * Route recording (skip while stopped or movement < 5 m).
                     */
                    if (currentSpeedKmh == 0f) {
                        return
                    }

                    val newPoint = Point.fromLngLat(location.longitude, location.latitude)
                    val currentList = _routePoints.value

                    if (currentList.isNotEmpty()) {
                        val lastPoint = currentList.last()
                        val results = FloatArray(1)

                        Location.distanceBetween(
                            lastPoint.latitude(),
                            lastPoint.longitude(),
                            newPoint.latitude(),
                            newPoint.longitude(),
                            results
                        )

                        if (results[0] < 5.0f) {
                            return
                        }

                        _rideDistance.value += results[0] / 1000f
                    }

                    _routePoints.value = currentList + newPoint
                }
            }

        mainScope.launch {
            phoneLocation.collect { location ->
                location?.toNavigationFix()?.let { navigation.onFix(it) }
            }
        }
        mainScope.launch {
            navigation.state.collect { state ->
                if (voiceLifecycle.isInitialized() && state !is NavigationState.Active &&
                    state !is NavigationState.Arrived
                ) voice.endSession()
                publishGuidanceNotification(state)
            }
        }
        mainScope.launch {
            navigation.state.collect { state ->
                if (state is NavigationState.Active) {
                    while (navigation.state.value is NavigationState.Active) {
                        navigation.checkLocation(currentFix())
                        delay(2_000L)
                    }
                }
            }
        }
    }

    /*
     * ------------------------------------------
     * LOCATION PERMISSION
     * ------------------------------------------
     */

    private fun hasLocationPermission(): Boolean {
        val fineGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        val coarseGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        return fineGranted || coarseGranted
    }

    /*
     * ------------------------------------------
     * SHARED BLUETOOTH TELEMETRY (RASPBERRY PI SPP)
     * ------------------------------------------
     *
     * Sends LOC:<lat>,<lng>\n through HelmetBluetoothManager so ride
     * telemetry and contact sync share one serialized SPP socket.
     */

    private fun sendTelemetryToHelmet(
        message: String,
        description: String
    ) {
        serviceScope.launch(Dispatchers.IO) {
            if (!_isTracking.value) return@launch

            val result =
                HelmetBluetoothManager.send(
                    context = this@LocationService,
                    message = message,
                    description = description,
                    retryOnStaleSocket = false
                )

            if (result != HelmetBluetoothManager.SendResult.SUCCESS) {
                Log.w(
                    TAG,
                    "Bluetooth telemetry not sent ($description): $result"
                )
            }
        }
    }

    /*
     * ------------------------------------------
     * START RIDE
     * ------------------------------------------
     */

    fun startTracking(): Boolean {
        if (_isTracking.value) {
            return true
        }

        if (!hasLocationPermission()) {
            Log.e(TAG, "Cannot start tracking: location permission is not granted")
            return false
        }

        snapJob?.cancel()
        snapJob = null

        lastMatchedInput = null
        _routePoints.value = emptyList()
        _matchedRoutePoints.value = emptyList()
        _rideDistance.value = 0f
        _maxSpeed.value = 0f
        _rideStartTime.value = System.currentTimeMillis()
        _speedHistory.value = emptyList()
        lastSpeedSampleTime = 0L
        lastSampledSpeedKmh = -1f
        lastLocationSendTime = 0L

        return try {
            startService(Intent(this, LocationService::class.java))
            startForeground(
                NOTIFICATION_ID,
                if (_isGeofenceMonitoring.value) {
                    GeofenceManager.buildMonitoringNotification(
                        context = this,
                        alsoTrackingRide = true
                    )
                } else {
                    createNotification()
                }
            )
            mutableRideSave.value = RideSave.READY
            _isTracking.value = true
            activeRideState = true
            check(updateLocationSubscription()) { "Location subscription unavailable" }
            if (navigation.start()) voice.prepare()

            snapJob =
                serviceScope.launch {
                    while (isActive && _isTracking.value) {
                        delay(30_000L)
                        if (_isTracking.value) {
                            snapToRoadNetwork()
                        }
                    }
                }

            Log.d(TAG, "Ride tracking started")
            true
        } catch (failure: Exception) {
            _isTracking.value = false
            activeRideState = false
            snapJob?.cancel()
            snapJob = null
            runCatching { updateLocationSubscription() }
            if (_isGeofenceMonitoring.value) {
                runCatching { updateForegroundNotification() }
            } else {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
            Log.e(TAG, "Unable to start ride tracking", failure)
            false
        }
    }

    /*
     * ------------------------------------------
     * STOP RIDE
     * ------------------------------------------
     */

    fun stopTracking() {
        if (!_isTracking.value) {
            return
        }

        _isTracking.value = false
        activeRideState = false
        navigation.end()
        runCatching { updateLocationSubscription() }
        snapJob?.cancel()
        snapJob = null

        /*
         * Close shared Bluetooth connection when ride ends.
         */
        HelmetBluetoothManager.disconnectAsync()

        try {
            if (_isGeofenceMonitoring.value) {
                updateForegroundNotification()
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop foreground service", e)
        }

        Log.d(TAG, "Ride tracking stopped")
    }

    /*
     * ------------------------------------------
     * BORROWER MODE GEOFENCE MONITORING
     * ------------------------------------------
     */

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent == null) {
            // Service restarted by the OS after killing a sticky process:
            // restore persisted active Borrower Mode monitoring if applicable.
            serviceScope.launch {
                val restored = GeofenceManager.ensureLoaded(this@LocationService)
                if (restored.isActive && hasLocationPermission()) {
                    withContext(Dispatchers.Main) {
                        startGeofenceMonitoring()
                    }
                } else if (!_isTracking.value) {
                    stopSelf()
                }
            }
            return START_STICKY
        }

        return when (intent.action) {
            ACTION_START_GEOFENCE_MONITORING -> {
                val started = startGeofenceMonitoring()
                if (!started && !_isTracking.value) {
                    stopSelf()
                }
                if (_isGeofenceMonitoring.value) START_STICKY else START_NOT_STICKY
            }

            ACTION_STOP_GEOFENCE_MONITORING -> {
                stopGeofenceMonitoring()
                START_NOT_STICKY
            }

            else -> {
                if (_isGeofenceMonitoring.value) START_STICKY else START_NOT_STICKY
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startGeofenceMonitoring(): Boolean {
        if (!hasLocationPermission()) {
            Log.e(TAG, "Cannot start geofence monitoring: location permission not granted")
            return false
        }

        if (_isGeofenceMonitoring.value) {
            updateForegroundNotification()
            return true
        }

        return try {
            startForeground(
                NOTIFICATION_ID,
                GeofenceManager.buildMonitoringNotification(
                    context = this,
                    alsoTrackingRide = _isTracking.value
                )
            )

            val request =
                LocationRequest.Builder(
                    Priority.PRIORITY_HIGH_ACCURACY,
                    4000L
                )
                    .setMinUpdateIntervalMillis(2000L)
                    .setMinUpdateDistanceMeters(3f)
                    .build()

            fusedLocationClient.requestLocationUpdates(
                request,
                geofenceLocationCallback,
                Looper.getMainLooper()
            )

            _isGeofenceMonitoring.value = true
            updateForegroundNotification()
            Log.d(TAG, "Borrower Mode geofence monitoring started")
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting geofence monitoring", e)
            _isGeofenceMonitoring.value = false
            if (!_isTracking.value) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error starting geofence monitoring", e)
            _isGeofenceMonitoring.value = false
            if (!_isTracking.value) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            }
            false
        }
    }

    fun stopGeofenceMonitoring() {
        val wasMonitoring = _isGeofenceMonitoring.value
        _isGeofenceMonitoring.value = false

        try {
            fusedLocationClient.removeLocationUpdates(geofenceLocationCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove geofence location updates", e)
        }

        if (_isTracking.value) {
            updateForegroundNotification()
        } else {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove foreground notification", e)
            }
            if (wasMonitoring) {
                stopSelf()
            }
        }

        Log.d(TAG, "Borrower Mode geofence monitoring stopped")
    }

    private fun updateForegroundNotification() {
        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val navState = navigation.state.value
        val notification = when {
            _isTracking.value && (navState is NavigationState.Active || navState is NavigationState.Arrived) ->
                createNotification()
            _isTracking.value && _isGeofenceMonitoring.value ->
                GeofenceManager.buildMonitoringNotification(
                    context = this,
                    alsoTrackingRide = true
                )
            _isGeofenceMonitoring.value ->
                GeofenceManager.buildMonitoringNotification(
                    context = this,
                    alsoTrackingRide = false
                )
            else ->
                createNotification()
        }

        manager.notify(NOTIFICATION_ID, notification)
    }

    /*
     * ------------------------------------------
     * ROAD SNAPPING
     * ------------------------------------------
     */

    private suspend fun snapToRoadNetwork() {
        if (BuildConfig.OSRM_URL.isBlank() ||
            BuildConfig.OSRM_URL.trimEnd('/') == "https://router.project-osrm.org" ||
            routingProviderForTest != null
        ) return
        val points = _routePoints.value
        if (points.size < 2 || points === lastMatchedInput) return
        lastMatchedInput = points
        val stride = ((points.size - 1) / 90) + 1
        val sample = points.filterIndexed { index, _ -> index % stride == 0 || index == points.lastIndex }
        val coordinates = sample.joinToString(";") { "${it.longitude()},${it.latitude()}" }
        try {
            val result = requestJson(
                providerUrl(
                    BuildConfig.OSRM_URL,
                    "/match/v1/driving/$coordinates?overview=full&geometries=geojson"
                )
            )
            val matchings = result.optJSONArray("matchings") ?: return
            // Retain the raw trace when the road matcher returns discontinuous sections.
            if (matchings.length() != 1) return
            val positions = matchings.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
            val matched = (0 until positions.length()).map { index ->
                val position = positions.getJSONArray(index)
                Point.fromLngLat(position.getDouble(0), position.getDouble(1))
            }
            if (matched.size >= 2) _matchedRoutePoints.value = matched
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w(TAG, "Road matching unavailable")
        }
    }

    /*
     * ------------------------------------------
     * NOTIFICATION
     * ------------------------------------------
     */

    private fun createNotification(): Notification {
        val channelId = "shelmet_location"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                channelId,
                "Shelmet Ride Tracking",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        val state = navigation.state.value
        val destination = state.destination()
        val guidance = when (state) {
            is NavigationState.Active -> when (state.status) {
                NavigationState.Status.GUIDING -> state.progress?.let {
                    "${distanceLabel(it.nextDistance)} · ${it.next.instruction}"
                }
                NavigationState.Status.LOCATING -> "Waiting for accurate GPS"
                NavigationState.Status.CHECKING_ROUTE -> "Checking your position"
                NavigationState.Status.REROUTING -> "Recalculating route"
                NavigationState.Status.REROUTE_FAILED -> "Route unavailable · retrying when possible"
            }
            is NavigationState.Arrived -> "You have arrived"
            else -> null
        }
        val launch = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.OPEN_LIVE_DATA, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(if (guidance != null) destination?.name ?: "SHELMET Navigation" else "Shelmet Ride Active")
            .setContentText(guidance ?: "Tracking your ride location")
            .setStyle(NotificationCompat.BigTextStyle().bigText(guidance ?: "Tracking your ride location"))
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    1001,
                    launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private var lastNotificationMs = 0L
    private var lastNotificationStatus: Any? = null

    private fun publishGuidanceNotification(state: NavigationState) {
        if (!_isTracking.value) return
        val status = (state as? NavigationState.Active)?.status ?: state::class
        val now = SystemClock.elapsedRealtime()
        if (status == lastNotificationStatus && now - lastNotificationMs < 3_000) return
        lastNotificationMs = now
        lastNotificationStatus = status
        updateForegroundNotification()
    }

    /*
     * ------------------------------------------
     * SERVICE DESTROY
     * ------------------------------------------
     */

    override fun onDestroy() {
        try {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove location updates", e)
        }

        try {
            fusedLocationClient.removeLocationUpdates(geofenceLocationCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove geofence location updates", e)
        }

        HelmetBluetoothManager.disconnectAsync()

        _isTracking.value = false
        _isGeofenceMonitoring.value = false
        activeRideState = false

        mainScope.cancel()
        if (voiceLifecycle.isInitialized()) voice.close()
        serviceScope.cancel()

        super.onDestroy()
    }

    companion object {
        @VisibleForTesting internal var routingProviderForTest: RoutingProvider? = null
        @VisibleForTesting internal var locationUpdatesForTest: ((LocationCallback?) -> Unit)? = null

        private const val TAG = "LocationService"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START_GEOFENCE_MONITORING =
            "com.example.smarthelmet.action.START_GEOFENCE_MONITORING"

        const val ACTION_STOP_GEOFENCE_MONITORING =
            "com.example.smarthelmet.action.STOP_GEOFENCE_MONITORING"

        /*
         * Process-wide ride state.
         *
         * MainActivity checks this in onDestroy() so closing the activity
         * does not disconnect the shared SPP socket during an active ride.
         */
        @Volatile
        private var activeRideState = false

        @JvmStatic
        fun isRideActive(): Boolean {
            return activeRideState
        }

        fun startGeofenceMonitoring(context: Context) {
            val intent = Intent(context, LocationService::class.java).apply {
                action = ACTION_START_GEOFENCE_MONITORING
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopGeofenceMonitoring(context: Context) {
            val intent = Intent(context, LocationService::class.java).apply {
                action = ACTION_STOP_GEOFENCE_MONITORING
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to deliver stop geofence intent", e)
            }
        }
    }
}

package com.example.smarthelmet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.PendingIntent
import android.location.Location
import android.os.SystemClock
import com.example.smarthelmet.navigation.*
import kotlinx.coroutines.flow.collect
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.smarthelmet.database.RideEntity
import com.example.smarthelmet.database.RideDatabase
import com.example.smarthelmet.database.TelemetryPoint
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.maplibre.geojson.Point
import java.util.UUID
import kotlin.math.abs

class LocationService : Service() {

    private val binder = LocalBinder()
    private val mainScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val mutableLocation = MutableStateFlow<Location?>(null)
    val phoneLocation: StateFlow<Location?> = mutableLocation
    private val voiceLifecycle = lazy { VoiceGuidance(applicationContext) }
    val voice by voiceLifecycle
    val navigation by lazy {
        NavigationSession(mainScope, routingProviderForTest ?: OsrmRouter(), SystemClock::elapsedRealtime,
            System::currentTimeMillis, { voice.speak(it) }, { voice.stop() })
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
            if (locationOverride == null) fusedLocationClient.removeLocationUpdates(locationCallback)
            else locationOverride(null)
            requestingLocation = false
            mutableLocation.value = null
            return false
        }
        requestingLocation = true
        locationUpdatesForTest?.let { feed ->
            feed(locationCallback)
            return true
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000)
            .setMinUpdateIntervalMillis(500)
            .setMaxUpdateAgeMillis(3_000)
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableRideSave.value = RideSave.FAILED
            }
        }
    }

    private fun rideSnapshot(name: String): RideEntity = RideEntity(
        name = name, startTime = rideStartTime.value,
        durationMs = (System.currentTimeMillis() - rideStartTime.value).coerceAtLeast(0),
        distanceKm = rideDistance.value, maxSpeedKmh = maxSpeed.value,
        rawRoutePoints = routePoints.value, matchedRoutePoints = matchedRoutePoints.value,
        speedHistory = speedHistory.value
    )

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback

    private val serviceScope =
        CoroutineScope(Dispatchers.IO + SupervisorJob())

    /*
     * Prevent overlapping Bluetooth operations.
     *
     * Speed and location messages both use the same SPP socket,
     * so they must never try to connect/write simultaneously.
     */
    private val bluetoothMutex = Mutex()

    private var snapJob: Job? = null
    private var lastMatchedInput: List<Point>? = null

    /*
     * Persistent Bluetooth SPP connection to LilyGO.
     */
    private var telemetrySocket: BluetoothSocket? = null

    private val sppUuid: UUID =
        UUID.fromString(
            "00001101-0000-1000-8000-00805F9B34FB"
        )

    /*
     * Route data.
     */
    private val _routePoints =
        MutableStateFlow<List<Point>>(emptyList())

    val routePoints: StateFlow<List<Point>> =
        _routePoints

    private val _matchedRoutePoints =
        MutableStateFlow<List<Point>>(emptyList())

    val matchedRoutePoints: StateFlow<List<Point>> =
        _matchedRoutePoints

    /*
     * Ride state.
     */
    private val _isTracking =
        MutableStateFlow(false)

    val isTracking: StateFlow<Boolean> =
        _isTracking

    private val _rideDistance =
        MutableStateFlow(0f)

    val rideDistance: StateFlow<Float> =
        _rideDistance

    private val _maxSpeed =
        MutableStateFlow(0f)

    val maxSpeed: StateFlow<Float> =
        _maxSpeed

    private val _rideStartTime =
        MutableStateFlow(0L)

    val rideStartTime: StateFlow<Long> =
        _rideStartTime

    private val _speedHistory =
        MutableStateFlow<List<TelemetryPoint>>(emptyList())

    val speedHistory: StateFlow<List<TelemetryPoint>> =
        _speedHistory

    /*
     * Bluetooth timing.
     */
    private var lastSpeedSampleTime = 0L

    private var lastSampledSpeedKmh = -1f

    private var lastBluetoothSendTime = 0L

    /*
     * Phone location is sent approximately once per second.
     */
    private var lastLocationSendTime = 0L

    inner class LocalBinder : Binder() {

        fun getService(): LocationService =
            this@LocationService
    }

    override fun onBind(intent: Intent?): IBinder =
        binder

    override fun onCreate() {

        super.onCreate()

        fusedLocationClient =
            LocationServices.getFusedLocationProviderClient(
                this
            )

        locationCallback =
            object : LocationCallback() {

                override fun onLocationResult(
                    result: LocationResult
                ) {

                    val location = result.lastLocation ?: return
                    val fix = location.toNavigationFix() ?: return
                    mutableLocation.value = location
                    if (!_isTracking.value ||
                        SystemClock.elapsedRealtime() - fix.elapsedMs !in 0..8_000L
                    ) return

                    /*
                     * Ignore poor-quality GPS fixes.
                     */
                    if (
                        location.hasAccuracy() &&
                        location.accuracy > 15f
                    ) {
                        return
                    }

                    /*
                     * GPS speed is m/s.
                     * Convert to km/h.
                     */
                    var currentSpeedKmh =
                        location.speed * 3.6f

                    /*
                     * Ignore very small GPS drift.
                     */
                    if (currentSpeedKmh < 4.0f) {
                        currentSpeedKmh = 0f
                    }

                    /*
                     * Update maximum speed.
                     */
                    if (
                        currentSpeedKmh >
                        _maxSpeed.value
                    ) {

                        _maxSpeed.value =
                            currentSpeedKmh
                    }

                    val currentTime =
                        System.currentTimeMillis()

                    /*
                     * ------------------------------------------
                     * SPEED HISTORY
                     * ------------------------------------------
                     */

                    val timeSinceLastSample =
                        currentTime -
                                lastSpeedSampleTime

                    val speedDelta =
                        abs(
                            currentSpeedKmh -
                                    lastSampledSpeedKmh
                        )

                    if (
                        lastSampledSpeedKmh < 0f ||
                        timeSinceLastSample >= 5000L ||
                        speedDelta >= 5f
                    ) {

                        val elapsedSec =
                            (
                                    (
                                            currentTime -
                                                    _rideStartTime.value
                                            ) / 1000L
                                    ).toInt()

                        _speedHistory.value =
                            _speedHistory.value +
                                    TelemetryPoint(
                                        timeSec = elapsedSec,
                                        speedKmh = currentSpeedKmh,
                                        lat = location.latitude,
                                        lng = location.longitude
                                    )

                        lastSpeedSampleTime =
                            currentTime

                        lastSampledSpeedKmh =
                            currentSpeedKmh
                    }

                    /*
                     * ------------------------------------------
                     * BLUETOOTH SPEED
                     * ------------------------------------------
                     *
                     * Existing protocol:
                     *
                     * S:67
                     */

                    val timeSinceLastSpeedSend =
                        currentTime -
                                lastBluetoothSendTime

                    val requiredSpeedInterval =
                        if (currentSpeedKmh >= 10f) {
                            500L
                        } else {
                            2000L
                        }

                    if (
                        timeSinceLastSpeedSend >=
                        requiredSpeedInterval
                    ) {

                        sendTelemetryToHelmet(
                            "S:${currentSpeedKmh.toInt()}\n",
                            "speed ${currentSpeedKmh.toInt()} km/h"
                        )

                        lastBluetoothSendTime =
                            currentTime
                    }

                    /*
                     * ------------------------------------------
                     * BLUETOOTH PHONE LOCATION
                     * ------------------------------------------
                     *
                     * Send:
                     *
                     * LOC:12.971600,77.594600
                     *
                     * The LilyGO stores the latest value.
                     * This means the SOS button can immediately
                     * use the most recent phone location.
                     */

                    val timeSinceLastLocationSend =
                        currentTime -
                                lastLocationSendTime

                    if (
                        timeSinceLastLocationSend >=
                        1000L
                    ) {

                        val locationMessage =
                            "LOC:" +
                                    location.latitude +
                                    "," +
                                    location.longitude +
                                    "\n"

                        sendTelemetryToHelmet(
                            locationMessage,
                            "phone location"
                        )

                        lastLocationSendTime =
                            currentTime
                    }

                    /*
                     * ------------------------------------------
                     * ROUTE RECORDING
                     * ------------------------------------------
                     */

                    /*
                     * Do not record route points while stopped.
                     */
                    if (currentSpeedKmh == 0f) {
                        return
                    }

                    val newPoint =
                        Point.fromLngLat(
                            location.longitude,
                            location.latitude
                        )

                    val currentList =
                        _routePoints.value

                    if (currentList.isNotEmpty()) {

                        val lastPoint =
                            currentList.last()

                        val results =
                            FloatArray(1)

                        android.location.Location.distanceBetween(
                            lastPoint.latitude(),
                            lastPoint.longitude(),
                            newPoint.latitude(),
                            newPoint.longitude(),
                            results
                        )

                        /*
                         * Ignore movement smaller than 5m.
                         */
                        if (results[0] < 5.0f) {
                            return
                        }

                        _rideDistance.value +=
                            results[0] / 1000f
                    }

                    _routePoints.value =
                        currentList + newPoint
                }
            }
        mainScope.launch { phoneLocation.collect { location ->
            location?.toNavigationFix()?.let { navigation.onFix(it) }
        } }
        mainScope.launch { navigation.state.collect(::publishGuidanceNotification) }
        mainScope.launch {
            navigation.state.collect { state ->
                if (state is NavigationState.Active) {
                    while (navigation.state.value is NavigationState.Active) {
                        navigation.checkLocation(currentFix())
                        delay(2_000)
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
     * BLUETOOTH PERMISSION
     * ------------------------------------------
     */

    private fun hasBluetoothConnectPermission(): Boolean {

        if (
            Build.VERSION.SDK_INT <
            Build.VERSION_CODES.S
        ) {
            return true
        }

        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /*
     * ------------------------------------------
     * GENERIC BLUETOOTH TELEMETRY
     * ------------------------------------------
     *
     * Both:
     *
     * S:67
     *
     * and:
     *
     * LOC:12.9716,77.5946
     *
     * go through this function.
     *
     * This guarantees that only ONE SPP connection
     * is used.
     */

    @SuppressLint("MissingPermission")
    private fun sendTelemetryToHelmet(
        message: String,
        description: String
    ) {

        serviceScope.launch(Dispatchers.IO) {

            bluetoothMutex.withLock {
                if (!_isTracking.value) return@withLock

                if (!hasBluetoothConnectPermission()) {

                    Log.w(
                        TAG,
                        "Bluetooth telemetry skipped: BLUETOOTH_CONNECT not granted"
                    )

                    return@withLock
                }

                try {

                    val adapter =
                        BluetoothAdapter.getDefaultAdapter()

                    if (adapter == null) {

                        Log.w(
                            TAG,
                            "Bluetooth adapter is unavailable"
                        )

                        return@withLock
                    }

                    if (!adapter.isEnabled) {

                        Log.w(
                            TAG,
                            "Bluetooth is disabled"
                        )

                        return@withLock
                    }

                    /*
                     * Reuse existing connection.
                     */
                    if (
                        telemetrySocket == null ||
                        !telemetrySocket!!.isConnected
                    ) {

                        val device =
                            adapter.bondedDevices
                                .find {
                                    it.name ==
                                            "SmartHelmet"
                                }

                        if (device == null) {

                            Log.w(
                                TAG,
                                "Paired SmartHelmet device not found"
                            )

                            return@withLock
                        }

                        Log.d(
                            TAG,
                            "Connecting to SmartHelmet for telemetry"
                        )

                        telemetrySocket =
                            device.createRfcommSocketToServiceRecord(
                                sppUuid
                            )

                        telemetrySocket?.connect()
                    }

                    if (
                        telemetrySocket?.isConnected ==
                        true
                    ) {

                        telemetrySocket
                            ?.outputStream
                            ?.write(
                                message.toByteArray(
                                    Charsets.UTF_8
                                )
                            )

                        telemetrySocket
                            ?.outputStream
                            ?.flush()

                        Log.d(
                            TAG,
                            "Sent telemetry: $description"
                        )

                    } else {

                        Log.w(
                            TAG,
                            "Bluetooth socket is not connected"
                        )
                    }

                } catch (e: Exception) {

                    Log.e(
                        TAG,
                        "Failed to send telemetry: $description",
                        e
                    )

                    try {

                        telemetrySocket?.close()

                    } catch (closeException: Exception) {

                        Log.w(
                            TAG,
                            "Failed to close Bluetooth socket",
                            closeException
                        )
                    }

                    telemetrySocket = null
                }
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

            Log.e(
                TAG,
                "Cannot start tracking: location permission is not granted"
            )

            return false
        }

        /*
         * Cancel old road-snapping loop.
         */
        snapJob?.cancel()
        snapJob = null

        /*
         * Reset ride state.
         */
        lastMatchedInput = null
        _routePoints.value =
            emptyList()

        _matchedRoutePoints.value =
            emptyList()

        _rideDistance.value =
            0f

        _maxSpeed.value =
            0f

        _rideStartTime.value =
            System.currentTimeMillis()

        _speedHistory.value =
            emptyList()

        lastSpeedSampleTime =
            0L

        lastSampledSpeedKmh =
            -1f

        lastBluetoothSendTime =
            0L

        lastLocationSendTime =
            0L

        try {
            // This call originates in the visible Live Data screen.
            startService(Intent(this, LocationService::class.java))
            startForeground(NOTIFICATION_ID, createNotification())
            mutableRideSave.value = RideSave.READY
            _isTracking.value = true
            activeRideState = true
            check(updateLocationSubscription()) { "Location subscription unavailable" }
            if (navigation.start()) voice.prepare()

            snapJob =
                serviceScope.launch {

                    while (
                        isActive &&
                        _isTracking.value
                    ) {

                        delay(30_000L)

                        if (_isTracking.value) {
                            snapToRoadNetwork()
                        }
                    }
                }

            Log.d(
                TAG,
                "Ride tracking started"
            )

            return true

        } catch (failure: Exception) {
            _isTracking.value = false
            activeRideState = false
            snapJob?.cancel()
            snapJob = null
            runCatching { updateLocationSubscription() }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            Log.e(TAG, "Unable to start ride tracking", failure)
            return false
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

        /*
         * Mark the ride inactive immediately so another part of the
         * app can safely begin contact synchronization while cleanup
         * is still finishing.
         */
        _isTracking.value = false
        activeRideState = false
        navigation.end()
        runCatching { updateLocationSubscription() }
        snapJob?.cancel()
        snapJob = null

        /*
         * Close Bluetooth connection when ride ends.
         */
        try {

            telemetrySocket?.close()

        } catch (e: Exception) {

            Log.w(
                TAG,
                "Failed to close Bluetooth socket",
                e
            )
        }

        telemetrySocket = null

        try {

            stopForeground(
                STOP_FOREGROUND_REMOVE
            )

        } catch (e: Exception) {

            Log.w(
                TAG,
                "Failed to stop foreground service",
                e
            )
        }

        stopSelf()
        Log.d(TAG, "Ride tracking stopped")
    }

    /*
     * ------------------------------------------
     * ROAD SNAPPING
     * ------------------------------------------
     *
     * Keep your existing implementation here.
     * The code below is the same structure your
     * current LocationService uses.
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
            val result = requestJson(providerUrl(BuildConfig.OSRM_URL,
                "/match/v1/driving/$coordinates?overview=full&geometries=geojson"))
            val matchings = result.optJSONArray("matchings") ?: return
            // Retain the raw trace when the road matcher returns discontinuous sections.
            if (matchings.length() != 1) return
            val positions = matchings.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
            val matched = (0 until positions.length()).map { index ->
                val position = positions.getJSONArray(index)
                Point.fromLngLat(position.getDouble(0), position.getDouble(1))
            }
            if (matched.size >= 2) _matchedRoutePoints.value = matched
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w(TAG, "Road matching unavailable")
        }
    }

    private fun createNotification(): Notification {
        val channelId = "shelmet_location"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channelId, "Shelmet Ride Tracking",
            NotificationManager.IMPORTANCE_LOW))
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
            .setContentIntent(PendingIntent.getActivity(this, 1001, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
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
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
    }

    /*
     * ------------------------------------------
     * SERVICE DESTROY
     * ------------------------------------------
     */

    override fun onDestroy() {

        try {

            fusedLocationClient
                .removeLocationUpdates(
                    locationCallback
                )

        } catch (e: Exception) {

            Log.w(
                TAG,
                "Failed to remove location updates",
                e
            )
        }

        try {

            telemetrySocket?.close()

        } catch (e: Exception) {

            Log.w(
                TAG,
                "Failed to close Bluetooth socket",
                e
            )
        }

        telemetrySocket = null

        _isTracking.value =
            false

        activeRideState = false

        mainScope.cancel()
        if (voiceLifecycle.isInitialized()) voice.close()
        serviceScope.cancel()

        super.onDestroy()
    }

    companion object {
        @VisibleForTesting internal var routingProviderForTest: RoutingProvider? = null
        @VisibleForTesting internal var locationUpdatesForTest: ((LocationCallback?) -> Unit)? = null


        private const val TAG =
            "LocationService"

        private const val NOTIFICATION_ID =
            1001

        /*
         * Process-wide ride state.
         *
         * MainActivity uses this to prevent contact-sync attempts
         * while the Bluetooth SPP connection is being used for
         * live ride telemetry.
         */
        @Volatile
        private var activeRideState = false

        @JvmStatic
        fun isRideActive(): Boolean {
            return activeRideState
        }
    }
}

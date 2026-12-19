package com.example.smarthelmet.geofence

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.smarthelmet.MainActivity
import com.example.smarthelmet.database.BorrowerGeofence
import com.example.smarthelmet.database.RideDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.util.Locale

enum class GeofenceInsideStatus {
    UNKNOWN,
    INSIDE,
    OUTSIDE
}

enum class GeofenceTransitionEvent {
    NONE,
    ENTERED_INITIAL,
    EXITED,
    RETURNED_INSIDE
}

data class BorrowerGeofenceState(
    val isInitialized: Boolean = false,
    val isActive: Boolean = false,
    val geofenceId: Long? = null,
    val polygon: List<GeoPoint> = emptyList(),
    val borrowerName: String = "",
    val speedLimitKmh: Int = 0,
    val alertPhoneNumber: String = "",
    val createdAt: Long = 0L,
    val insideStatus: GeofenceInsideStatus = GeofenceInsideStatus.UNKNOWN,
    val lastLat: Double? = null,
    val lastLng: Double? = null,
    val lastAccuracyMeters: Float? = null,
    val lastUpdatedAt: Long? = null,
    val isSimulatedLocation: Boolean = false,
    val breachCount: Int = 0,
    val lastBreachAt: Long? = null,
    val lastKnownAreaSqMeters: Double = 0.0,
    val currentSpeedKmh: Float = 0f,
    val isSpeedExceeded: Boolean = false
)

/**
 * Pure Kotlin state-transition tracker with GPS accuracy filtering and
 * consecutive-sample hysteresis to prevent false breach alerts from
 * single noisy GPS jumps.
 */
class GeofenceTransitionTracker(
    private val maxAcceptableAccuracyMeters: Float = DEFAULT_MAX_ACCURACY_METERS,
    private val requiredConsecutiveSamples: Int = DEFAULT_CONSECUTIVE_SAMPLES
) {
    var currentStatus: GeofenceInsideStatus = GeofenceInsideStatus.UNKNOWN
        private set

    private var pendingStatus: GeofenceInsideStatus? = null
    private var pendingCount: Int = 0

    fun reset(initialStatus: GeofenceInsideStatus = GeofenceInsideStatus.UNKNOWN) {
        currentStatus = initialStatus
        pendingStatus = null
        pendingCount = 0
    }

    /**
     * Evaluates a new location fix against [polygon].
     *
     * Returns [GeofenceTransitionEvent.EXITED] when transitioning to a confirmed
     * OUTSIDE state from either INSIDE or UNKNOWN (so users are notified even if
     * the first accurate fix after activation is already outside). Re-arming for
     * another exit alert happens only after returning INSIDE.
     */
    fun evaluate(
        point: GeoPoint,
        polygon: List<GeoPoint>,
        accuracyMeters: Float?,
        isSimulated: Boolean = false
    ): GeofenceTransitionEvent {
        if (!point.isValid() || polygon.size < GeofencePolygonUtils.MIN_DISTINCT_VERTICES) {
            return GeofenceTransitionEvent.NONE
        }

        if (!isSimulated && accuracyMeters != null && accuracyMeters > maxAcceptableAccuracyMeters) {
            return GeofenceTransitionEvent.NONE
        }

        val observed = if (GeofencePolygonUtils.isPointInsidePolygon(point, polygon)) {
            GeofenceInsideStatus.INSIDE
        } else {
            GeofenceInsideStatus.OUTSIDE
        }

        if (observed == currentStatus) {
            pendingStatus = null
            pendingCount = 0
            return GeofenceTransitionEvent.NONE
        }

        val needed = if (isSimulated) 1 else requiredConsecutiveSamples
        if (pendingStatus == observed) {
            pendingCount += 1
        } else {
            pendingStatus = observed
            pendingCount = 1
        }

        if (pendingCount < needed) {
            return GeofenceTransitionEvent.NONE
        }

        val previous = currentStatus
        currentStatus = observed
        pendingStatus = null
        pendingCount = 0

        return when {
            observed == GeofenceInsideStatus.OUTSIDE &&
                (previous == GeofenceInsideStatus.INSIDE || previous == GeofenceInsideStatus.UNKNOWN) ->
                GeofenceTransitionEvent.EXITED

            previous == GeofenceInsideStatus.OUTSIDE && observed == GeofenceInsideStatus.INSIDE ->
                GeofenceTransitionEvent.RETURNED_INSIDE

            previous == GeofenceInsideStatus.UNKNOWN && observed == GeofenceInsideStatus.INSIDE ->
                GeofenceTransitionEvent.ENTERED_INITIAL

            else -> GeofenceTransitionEvent.NONE
        }
    }

    companion object {
        const val DEFAULT_MAX_ACCURACY_METERS = 35f
        const val DEFAULT_CONSECUTIVE_SAMPLES = 2
    }
}

/**
 * Coordinates Borrower Mode state, Room persistence, transition evaluation,
 * breach notification, and SMS fallback alert (using saved emergency contact).
 */
object GeofenceManager {

    private const val TAG = "GeofenceManager"

    const val ALERT_CHANNEL_ID = "shelmet_geofence_alerts"
    const val MONITORING_CHANNEL_ID = "shelmet_geofence_monitoring"
    const val BREACH_NOTIFICATION_ID = 2001
    const val SPEED_BREACH_NOTIFICATION_ID = 2002
    const val EXTRA_OPEN_ROUTE = "open_route"
    const val ROUTE_BORROWER_MODE = "borrower_mode"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val stateMutex = Mutex()
    private val tracker = GeofenceTransitionTracker()

    private val _state = MutableStateFlow(BorrowerGeofenceState())
    val state: StateFlow<BorrowerGeofenceState> = _state.asStateFlow()

    @Volatile
    private var hasAttemptedLoad = false

    fun isActive(): Boolean = _state.value.isActive

    suspend fun ensureLoaded(context: Context): BorrowerGeofenceState {
        val appContext = context.applicationContext
        return stateMutex.withLock {
            if (hasAttemptedLoad && _state.value.isInitialized) {
                return@withLock _state.value
            }

            ensureNotificationChannels(appContext)

            val dao = RideDatabase.getDatabase(appContext).borrowerGeofenceDao()
            val active = dao.getActiveGeofence()

            if (active != null && active.polygonCoordinates.size >= GeofencePolygonUtils.MIN_DISTINCT_VERTICES) {
                val closed = GeofencePolygonUtils.closePolygon(active.polygonCoordinates)
                val restoredStatus = when (active.lastKnownInsideStatus) {
                    true -> GeofenceInsideStatus.INSIDE
                    false -> GeofenceInsideStatus.OUTSIDE
                    null -> GeofenceInsideStatus.UNKNOWN
                }
                tracker.reset(restoredStatus)

                _state.value = BorrowerGeofenceState(
                    isInitialized = true,
                    isActive = true,
                    geofenceId = active.id,
                    polygon = closed,
                    borrowerName = active.borrowerName,
                    speedLimitKmh = active.speedLimitKmh,
                    alertPhoneNumber = active.alertPhoneNumber,
                    createdAt = active.createdAt,
                    insideStatus = restoredStatus,
                    lastLat = active.lastKnownLat,
                    lastLng = active.lastKnownLng,
                    breachCount = active.breachCount,
                    lastBreachAt = active.lastBreachAt,
                    lastKnownAreaSqMeters = GeofencePolygonUtils.computeAreaSquareMeters(closed)
                )
            } else {
                tracker.reset(GeofenceInsideStatus.UNKNOWN)
                _state.value = BorrowerGeofenceState(isInitialized = true, isActive = false)
            }

            hasAttemptedLoad = true
            _state.value
        }
    }

    suspend fun activateGeofence(
        context: Context,
        rawPolygon: List<GeoPoint>,
        borrowerName: String,
        speedLimitKmh: Int,
        alertPhoneNumber: String = "",
        initialLocation: GeoPoint? = null,
        initialAccuracyMeters: Float? = null
    ): PolygonValidationResult {
        val validation = GeofencePolygonUtils.validatePolygon(rawPolygon)
        if (validation is PolygonValidationResult.Invalid) {
            return validation
        }

        val valid = validation as PolygonValidationResult.Valid
        val appContext = context.applicationContext
        ensureNotificationChannels(appContext)

        val cleanName = borrowerName.trim()
        val cleanPhone = alertPhoneNumber.trim()
        val now = System.currentTimeMillis()

        val initialInside = if (
            initialLocation != null &&
            initialLocation.isValid() &&
            (initialAccuracyMeters == null || initialAccuracyMeters <= GeofenceTransitionTracker.DEFAULT_MAX_ACCURACY_METERS)
        ) {
            GeofencePolygonUtils.isPointInsidePolygon(initialLocation, valid.closedPolygon)
        } else {
            null
        }

        val initialStatus = when (initialInside) {
            true -> GeofenceInsideStatus.INSIDE
            false -> GeofenceInsideStatus.OUTSIDE
            null -> GeofenceInsideStatus.UNKNOWN
        }

        val dao = RideDatabase.getDatabase(appContext).borrowerGeofenceDao()
        val newId = stateMutex.withLock {
            dao.deactivateAll(now)
            val id = dao.insertGeofence(
                BorrowerGeofence(
                    polygonCoordinates = valid.closedPolygon,
                    isActive = true,
                    createdAt = now,
                    borrowerName = cleanName,
                    speedLimitKmh = speedLimitKmh,
                    alertPhoneNumber = cleanPhone,
                    lastKnownInsideStatus = initialInside,
                    lastKnownLat = initialLocation?.latitude,
                    lastKnownLng = initialLocation?.longitude,
                    breachCount = if (initialInside == false) 1 else 0,
                    lastBreachAt = if (initialInside == false) now else null
                )
            )
            tracker.reset(initialStatus)
            hasAttemptedLoad = true

            _state.value = BorrowerGeofenceState(
                isInitialized = true,
                isActive = true,
                geofenceId = id,
                polygon = valid.closedPolygon,
                borrowerName = cleanName,
                speedLimitKmh = speedLimitKmh,
                alertPhoneNumber = cleanPhone,
                createdAt = now,
                insideStatus = initialStatus,
                lastLat = initialLocation?.latitude,
                lastLng = initialLocation?.longitude,
                lastAccuracyMeters = initialAccuracyMeters,
                lastUpdatedAt = if (initialLocation != null) now else null,
                isSimulatedLocation = false,
                breachCount = if (initialInside == false) 1 else 0,
                lastBreachAt = if (initialInside == false) now else null,
                lastKnownAreaSqMeters = valid.areaSquareMeters
            )
            id
        }

        // If the borrower is already outside when activated, notify immediately.
        if (initialInside == false && initialLocation != null) {
            notifyBoundaryBreach(
                context = appContext,
                phoneNumber = cleanPhone,
                borrowerName = cleanName,
                speedLimitKmh = speedLimitKmh,
                latitude = initialLocation.latitude,
                longitude = initialLocation.longitude
            )
        }

        Log.d(
            TAG,
            "Activated Borrower Mode #$newId for '$cleanName' (limit=$speedLimitKmh km/h, status=$initialStatus)"
        )
        return valid
    }

    suspend fun endBorrowerMode(context: Context) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val dao = RideDatabase.getDatabase(appContext).borrowerGeofenceDao()

        stateMutex.withLock {
            dao.deactivateAll(now)
            tracker.reset(GeofenceInsideStatus.UNKNOWN)
            hasAttemptedLoad = true
            _state.value = BorrowerGeofenceState(
                isInitialized = true,
                isActive = false
            )
        }

        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(BREACH_NOTIFICATION_ID)
            nm.cancel(SPEED_BREACH_NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to cancel notifications", e)
        }

        Log.d(TAG, "Borrower Mode ended and geofence deactivated")
    }

    fun onLocationUpdate(
        context: Context,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float?,
        isSimulated: Boolean = false,
        speedKmh: Float? = null
    ) {
        val appContext = context.applicationContext
        val point = GeoPoint(latitude = latitude, longitude = longitude)
        val current = _state.value
        if (!current.isActive || current.polygon.size < GeofencePolygonUtils.MIN_DISTINCT_VERTICES) {
            return
        }

        scope.launch {
            var persistId: Long? = null
            var persistInside: Boolean? = null
            var persistBreachCount = 0
            var persistLastBreachAt: Long? = null
            var event = GeofenceTransitionEvent.NONE
            var borrowerName = ""
            var speedLimit = 0
            var phone = ""
            var currentSpeed = current.currentSpeedKmh
            var isSpeedExceeded = current.isSpeedExceeded
            var newlyExceeded = false

            stateMutex.withLock {
                val activeState = _state.value
                if (!activeState.isActive || activeState.polygon.size < GeofencePolygonUtils.MIN_DISTINCT_VERTICES) {
                    return@withLock
                }

                if (
                    !isSimulated &&
                    accuracyMeters != null &&
                    accuracyMeters > GeofenceTransitionTracker.DEFAULT_MAX_ACCURACY_METERS
                ) {
                    return@withLock
                }

                currentSpeed = if (speedKmh != null && speedKmh >= 0f) {
                    if (speedKmh < 2.0f) 0f else speedKmh
                } else {
                    activeState.currentSpeedKmh
                }

                speedLimit = activeState.speedLimitKmh
                isSpeedExceeded = speedLimit > 0 && currentSpeed > speedLimit
                newlyExceeded = isSpeedExceeded && !activeState.isSpeedExceeded

                val now = System.currentTimeMillis()
                event = tracker.evaluate(
                    point = point,
                    polygon = activeState.polygon,
                    accuracyMeters = accuracyMeters,
                    isSimulated = isSimulated
                )

                val newStatus = tracker.currentStatus
                val newBreachCount = if (event == GeofenceTransitionEvent.EXITED) {
                    activeState.breachCount + 1
                } else {
                    activeState.breachCount
                }
                val newLastBreachAt = if (event == GeofenceTransitionEvent.EXITED) {
                    now
                } else {
                    activeState.lastBreachAt
                }

                _state.value = activeState.copy(
                    insideStatus = newStatus,
                    lastLat = latitude,
                    lastLng = longitude,
                    lastAccuracyMeters = accuracyMeters,
                    lastUpdatedAt = now,
                    isSimulatedLocation = isSimulated,
                    breachCount = newBreachCount,
                    lastBreachAt = newLastBreachAt,
                    currentSpeedKmh = currentSpeed,
                    isSpeedExceeded = isSpeedExceeded
                )

                persistId = activeState.geofenceId
                persistInside = when (newStatus) {
                    GeofenceInsideStatus.INSIDE -> true
                    GeofenceInsideStatus.OUTSIDE -> false
                    GeofenceInsideStatus.UNKNOWN -> null
                }
                persistBreachCount = newBreachCount
                persistLastBreachAt = newLastBreachAt
                borrowerName = activeState.borrowerName
                speedLimit = activeState.speedLimitKmh
                phone = activeState.alertPhoneNumber
            }

            if (persistId != null) {
                try {
                    RideDatabase.getDatabase(appContext)
                        .borrowerGeofenceDao()
                        .updateStatus(
                            id = persistId,
                            insideStatus = persistInside,
                            lat = latitude,
                            lng = longitude,
                            breachCount = persistBreachCount,
                            lastBreachAt = persistLastBreachAt
                        )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to persist geofence status update", e)
                }
            }

            if (event == GeofenceTransitionEvent.EXITED) {
                Log.w(TAG, "GEOFENCE EXIT detected at $latitude, $longitude — notifying owner")
                notifyBoundaryBreach(
                    context = appContext,
                    phoneNumber = phone,
                    borrowerName = borrowerName,
                    speedLimitKmh = speedLimit,
                    latitude = latitude,
                    longitude = longitude
                )
            }

            if (newlyExceeded) {
                Log.w(TAG, "SPEED LIMIT EXCEEDED: $currentSpeed km/h (limit=$speedLimit km/h) — notifying owner")
                notifySpeedBreach(
                    context = appContext,
                    borrowerName = borrowerName,
                    speedLimitKmh = speedLimit,
                    currentSpeedKmh = currentSpeed
                )
            }
        }
    }

    private fun notifyBoundaryBreach(
        context: Context,
        phoneNumber: String,
        borrowerName: String,
        speedLimitKmh: Int,
        latitude: Double,
        longitude: Double
    ) {
        postBreachNotification(
            context = context,
            borrowerName = borrowerName,
            speedLimitKmh = speedLimitKmh,
            latitude = latitude,
            longitude = longitude
        )
        sendBreachSms(
            context = context,
            phoneNumber = phoneNumber,
            borrowerName = borrowerName,
            speedLimitKmh = speedLimitKmh,
            latitude = latitude,
            longitude = longitude
        )
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasSmsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun postBreachNotification(
        context: Context,
        borrowerName: String,
        speedLimitKmh: Int,
        latitude: Double,
        longitude: Double
    ) {
        if (!hasNotificationPermission(context)) {
            Log.w(TAG, "Breach notification skipped: POST_NOTIFICATIONS not granted")
            return
        }

        ensureNotificationChannels(context)
        val riderLabel = borrowerName.ifBlank { "Borrower" }
        val coords = String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
        val body = "$riderLabel is outside your permitted riding area. " +
            "Limit: $speedLimitKmh km/h. Location: $coords"

        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setContentTitle("GEOGRAPHICAL BOUNDARY BREACHED!")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setVibrate(longArrayOf(0, 400, 200, 400, 200, 600))
            .setContentIntent(buildOpenBorrowerModePendingIntent(context, requestCode = 2001))
            .build()

        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(BREACH_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException posting breach notification", e)
        }
    }

    private fun notifySpeedBreach(
        context: Context,
        borrowerName: String,
        speedLimitKmh: Int,
        currentSpeedKmh: Float
    ) {
        if (!hasNotificationPermission(context)) {
            Log.w(TAG, "Speed breach notification skipped: POST_NOTIFICATIONS not granted")
            return
        }

        ensureNotificationChannels(context)
        val riderLabel = borrowerName.ifBlank { "Borrower" }
        val speedStr = String.format(Locale.US, "%.1f", currentSpeedKmh)
        val body = "$riderLabel exceeded speed limit! Speed: $speedStr km/h (Limit: $speedLimitKmh km/h)"

        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setContentTitle("SPEED LIMIT EXCEEDED!")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setVibrate(longArrayOf(0, 300, 150, 300))
            .setContentIntent(buildOpenBorrowerModePendingIntent(context, requestCode = 2002))
            .build()

        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(SPEED_BREACH_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException posting speed breach notification", e)
        }
    }

    private fun readFallbackEmergencyPhone(context: Context): String {
        val saved = context.getSharedPreferences("shelmet_contacts", Context.MODE_PRIVATE)
            .getString("contacts", null) ?: return ""
        return try {
            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                val entry = array.optString(i)
                val sep = entry.indexOf('|')
                if (sep > 0 && sep < entry.length - 1) {
                    val number = entry.substring(sep + 1).trim()
                    if (number.isNotEmpty()) return number
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun sendBreachSms(
        context: Context,
        phoneNumber: String,
        borrowerName: String,
        speedLimitKmh: Int,
        latitude: Double,
        longitude: Double
    ) {
        val destination = phoneNumber.trim()
            .ifEmpty { readFallbackEmergencyPhone(context) }
        if (destination.isEmpty()) {
            Log.w(TAG, "SMS breach alert skipped: no emergency contact number saved")
            return
        }
        if (!hasSmsPermission(context)) {
            Log.w(TAG, "SMS breach alert skipped: SEND_SMS permission not granted")
            return
        }

        val coords = String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
        val riderLabel = borrowerName.ifBlank { "Borrower" }
        val message = "Smart Helmet Alert: $riderLabel has left your permitted riding boundary. " +
            "Speed limit: $speedLimitKmh km/h. Location: $coords"

        try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }

            if (smsManager == null) {
                Log.w(TAG, "SMS breach alert skipped: SmsManager unavailable")
                return
            }

            val parts = smsManager.divideMessage(message)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(destination, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(destination, null, message, null, null)
            }
            Log.d(TAG, "Boundary breach SMS sent to $destination")
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException sending breach SMS", e)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send breach SMS", e)
        }
    }

    private fun ensureNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Borrower Mode Breach Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Immediate alerts when the borrower leaves the permitted riding area."
            enableVibration(true)
            enableLights(true)
        }

        val monitoringChannel = NotificationChannel(
            MONITORING_CHANNEL_ID,
            "Borrower Mode Monitoring",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Required background service indicator while Borrower Mode is active."
        }

        manager.createNotificationChannel(alertChannel)
        manager.createNotificationChannel(monitoringChannel)
    }

    fun buildMonitoringNotification(context: Context, alsoTrackingRide: Boolean): Notification {
        ensureNotificationChannels(context)
        val openIntent = buildOpenBorrowerModePendingIntent(context, requestCode = 2010)
        val title = if (alsoTrackingRide) {
            "Ride & Borrower Mode Active"
        } else {
            "Borrower Mode Active"
        }
        val text = if (alsoTrackingRide) {
            "Tracking ride and permitted boundary"
        } else {
            "Monitoring permitted riding area"
        }

        return NotificationCompat.Builder(context, MONITORING_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun buildOpenBorrowerModePendingIntent(
        context: Context,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_ROUTE, ROUTE_BORROWER_MODE)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

package com.example.smarthelmet

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.smarthelmet.geofence.GeofenceManager
import com.example.smarthelmet.models.BottomNavItem
import com.example.smarthelmet.models.Contact
import com.example.smarthelmet.ui.theme.SmartHelmetTheme
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    // ============================================================
    // LOCATION & NAVIGATION STATE
    // ============================================================

    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private var latitude by mutableStateOf("--")
    private var longitude by mutableStateOf("--")
    private var speed by mutableStateOf("--")
    private var accuracy by mutableStateOf("--")
    private var openLiveData by mutableStateOf(false)
    private var pendingNavigationRoute by mutableStateOf<String?>(null)

    private val locationCallback =
        object : LocationCallback() {

            override fun onLocationResult(
                locationResult: LocationResult
            ) {
                val location =
                    locationResult.lastLocation
                        ?: return

                accuracy =
                    String.format(
                        "%.1f",
                        location.accuracy
                    )

                latitude =
                    String.format(
                        "%.6f",
                        location.latitude
                    )

                longitude =
                    String.format(
                        "%.6f",
                        location.longitude
                    )

                val speedKmh =
                    location.speed * 3.6

                speed =
                    if (speedKmh < 1.0) {
                        "0.0"
                    } else {
                        String.format(
                            "%.1f",
                            speedKmh
                        )
                    }
            }
        }

    private fun hasLocationPermission(): Boolean {
        val fineGranted =
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        val coarseGranted =
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        return fineGranted || coarseGranted
    }

    private fun requestLocationPermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            LOCATION_PERMISSION_REQUEST_CODE
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasLocationPermission()) {
            return
        }

        val locationRequest =
            LocationRequest.Builder(
                Priority.PRIORITY_HIGH_ACCURACY,
                1000L
            )
                .setMinUpdateIntervalMillis(500L)
                .build()

        try {
            fusedLocationClient.requestLocationUpdates(
                locationRequest,
                locationCallback,
                Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }

    // ============================================================
    // FULLSCREEN
    // ============================================================

    private fun hideSystemBars() {
        val controller =
            WindowCompat.getInsetsController(
                window,
                window.decorView
            )

        controller.systemBarsBehavior =
            WindowInsetsControllerCompat
                .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        controller.hide(
            WindowInsetsCompat.Type.systemBars()
        )
    }

    // ============================================================
    // CONTACT SYNC (RASPBERRY PI BLUETOOTH SPP)
    // ============================================================

    @Suppress("UNUSED_PARAMETER")
    fun sendContactsToBluetooth(
        contacts: List<Contact>,
        riderName: String
    ) {
        if (!HelmetBluetoothManager.hasBluetoothConnectPermission(this)) {
            requestBluetoothPermission()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val contactString =
                contacts.joinToString(",") {
                    "${it.name}|${it.number}"
                }

            val contactsMessage =
                "CONTACTS:$contactString\n"

            val result =
                HelmetBluetoothManager.send(
                    context = this@MainActivity,
                    message = contactsMessage,
                    description = "contacts (${contacts.size})",
                    retryOnStaleSocket = true
                )

            withContext(Dispatchers.Main) {
                when (result) {
                    HelmetBluetoothManager.SendResult.SUCCESS -> {
                        Toast.makeText(
                            this@MainActivity,
                            "Contacts Synced to Helmet!",
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    HelmetBluetoothManager.SendResult.DEVICE_NOT_PAIRED -> {
                        Toast.makeText(
                            this@MainActivity,
                            "SmartHelmet not found! Please pair it and make sure the helmet is on.",
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    HelmetBluetoothManager.SendResult.BLUETOOTH_UNAVAILABLE,
                    HelmetBluetoothManager.SendResult.BLUETOOTH_DISABLED -> {
                        Toast.makeText(
                            this@MainActivity,
                            "Please enable Bluetooth and try again.",
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    HelmetBluetoothManager.SendResult.PERMISSION_DENIED -> {
                        requestBluetoothPermission()
                    }

                    HelmetBluetoothManager.SendResult.CONNECTION_FAILED,
                    HelmetBluetoothManager.SendResult.WRITE_FAILED -> {
                        Toast.makeText(
                            this@MainActivity,
                            "Connection failed! Is the helmet turned on?",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    // ============================================================
    // BLUETOOTH PERMISSIONS
    // ============================================================

    private fun requestBluetoothPermission() {
        if (
            android.os.Build.VERSION.SDK_INT >=
            android.os.Build.VERSION_CODES.S
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT
                ),
                BLUETOOTH_PERMISSION_REQUEST_CODE
            )

            Toast.makeText(
                this,
                "Allow Bluetooth permission, then tap 'Save & Sync' again.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // ============================================================
    // ACTIVITY
    // ============================================================

    override fun onCreate(
        savedInstanceState: Bundle?
    ) {
        super.onCreate(savedInstanceState)

        // --------------------------------------------------------
        // EDGE TO EDGE
        // --------------------------------------------------------

        enableEdgeToEdge()

        // --------------------------------------------------------
        // IMMERSIVE MODE
        // --------------------------------------------------------

        hideSystemBars()

        // --------------------------------------------------------
        // LOCATION
        // --------------------------------------------------------

        fusedLocationClient =
            LocationServices
                .getFusedLocationProviderClient(this)

        if (hasLocationPermission()) {
            startLocationUpdates()
        } else {
            requestLocationPermission()
        }

        // --------------------------------------------------------
        // BORROWER MODE RESTORE
        // --------------------------------------------------------

        // Restore persisted Borrower Mode geofence state (never auto-activates if ended).
        lifecycleScope.launch(Dispatchers.IO) {
            val geofenceState = GeofenceManager.ensureLoaded(applicationContext)
            if (geofenceState.isActive && hasLocationPermission()) {
                withContext(Dispatchers.Main) {
                    LocationService.startGeofenceMonitoring(applicationContext)
                }
            }
        }

        // --------------------------------------------------------
        // INTENT ROUTING (NAVIGATION & BORROWER BREACH ALERTS)
        // --------------------------------------------------------

        openLiveData = intent.getBooleanExtra(OPEN_LIVE_DATA, false)
        intent.removeExtra(OPEN_LIVE_DATA)

        intent?.getStringExtra(GeofenceManager.EXTRA_OPEN_ROUTE)?.let { target ->
            pendingNavigationRoute = target
        }

        // --------------------------------------------------------
        // UI
        // --------------------------------------------------------

        setContent {
            SmartHelmetTheme {
                val navController = rememberNavController()
                val navBackStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = navBackStackEntry?.destination?.route

                LaunchedEffect(openLiveData) {
                    if (openLiveData) {
                        navController.navigate(BottomNavItem.Telemetry.route) {
                            launchSingleTop = true
                        }
                        openLiveData = false
                    }
                }

                LaunchedEffect(pendingNavigationRoute) {
                    val target = pendingNavigationRoute ?: return@LaunchedEffect
                    navController.navigate(target) {
                        popUpTo(navController.graph.startDestinationId) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                    pendingNavigationRoute = null
                }

                Box(
                    modifier = Modifier.fillMaxSize()
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = BottomNavItem.Home.route,
                        modifier = Modifier.fillMaxSize(),
                        enterTransition = { EnterTransition.None },
                        exitTransition = { ExitTransition.None }
                    ) {
                        // ------------------------------------------------
                        // HOME
                        // ------------------------------------------------

                        composable(BottomNavItem.Home.route) {
                            HomeScreen(navController)
                        }

                        // ------------------------------------------------
                        // CONTACTS
                        // ------------------------------------------------

                        composable(BottomNavItem.Contacts.route) {
                            ManageContactsScreen(navController)
                        }

                        // ------------------------------------------------
                        // TELEMETRY & DESTINATION NAVIGATION
                        // ------------------------------------------------

                        composable(BottomNavItem.Telemetry.route) {
                            TelemetryScreen()
                        }

                        // ------------------------------------------------
                        // LEND BIKE (BORROWER MODE & GEOFENCE DRAWING)
                        // ------------------------------------------------

                        composable(BottomNavItem.Borrower.route) {
                            BorrowerModeScreen(
                                navController = navController,
                                currentLatStr = latitude,
                                currentLngStr = longitude
                            )
                        }

                        composable(
                            route = "$ROUTE_GEOFENCE_DRAWING?name={name}&speedLimit={speedLimit}",
                            arguments = listOf(
                                navArgument("name") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                                navArgument("speedLimit") {
                                    type = NavType.IntType
                                    defaultValue = 0
                                }
                            )
                        ) { backStackEntry ->
                            val argName = backStackEntry.arguments?.getString("name").orEmpty()
                            val argSpeedLimit = backStackEntry.arguments?.getInt("speedLimit") ?: 0

                            GeofenceDrawingScreen(
                                navController = navController,
                                borrowerName = argName,
                                speedLimitKmh = argSpeedLimit,
                                currentLatStr = latitude,
                                currentLngStr = longitude,
                                currentAccuracyStr = accuracy
                            )
                        }

                        // ------------------------------------------------
                        // HELPLINES
                        // ------------------------------------------------

                        composable(BottomNavItem.Helplines.route) {
                            HelplinesScreen(navController)
                        }
                    }

                    // ----------------------------------------------------
                    // BOTTOM NAVIGATION
                    // ----------------------------------------------------

                    if (currentRoute?.startsWith(ROUTE_GEOFENCE_DRAWING) != true) {
                        Box(
                            modifier = Modifier.align(Alignment.BottomCenter)
                        ) {
                            BottomNavigationBar(
                                navController = navController
                            )
                        }
                    }
                }
            }
        }
    }

    // ============================================================
    // NEW INTENT & RESUME
    // ============================================================

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(OPEN_LIVE_DATA, false)) {
            openLiveData = true
            intent.removeExtra(OPEN_LIVE_DATA)
        }
        intent.getStringExtra(GeofenceManager.EXTRA_OPEN_ROUTE)?.let { target ->
            pendingNavigationRoute = target
        }
    }

    override fun onResume() {
        super.onResume()

        hideSystemBars()

        if (hasLocationPermission()) {
            startLocationUpdates()
        }
    }

    // ============================================================
    // WINDOW FOCUS
    // ============================================================

    override fun onWindowFocusChanged(
        hasFocus: Boolean
    ) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus) {
            hideSystemBars()
        }
    }

    // ============================================================
    // PERMISSIONS
    // ============================================================

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        when (requestCode) {
            // ----------------------------------------------------
            // LOCATION
            // ----------------------------------------------------

            LOCATION_PERMISSION_REQUEST_CODE -> {
                if (hasLocationPermission()) {
                    startLocationUpdates()
                } else {
                    Toast.makeText(
                        this,
                        "Location permission is required for live ride data.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            // ----------------------------------------------------
            // BLUETOOTH
            // ----------------------------------------------------

            BLUETOOTH_PERMISSION_REQUEST_CODE -> {
                if (
                    android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.S
                ) {
                    val granted =
                        ActivityCompat.checkSelfPermission(
                            this,
                            Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED

                    if (granted) {
                        Toast.makeText(
                            this,
                            "Bluetooth permission granted. Tap 'Save & Sync' again.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    // ============================================================
    // DESTROY
    // ============================================================

    override fun onDestroy() {
        // --------------------------------------------------------
        // LOCATION
        // --------------------------------------------------------

        try {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // --------------------------------------------------------
        // HELMET BLUETOOTH (RASPBERRY PI SPP)
        // --------------------------------------------------------

        if (!LocationService.isRideActive()) {
            HelmetBluetoothManager.disconnectAsync()
        }

        super.onDestroy()
    }

    // ============================================================
    // CONSTANTS
    // ============================================================

    companion object {
        const val OPEN_LIVE_DATA = "com.example.smarthelmet.OPEN_LIVE_DATA"

        private const val LOCATION_PERMISSION_REQUEST_CODE = 100
        private const val BLUETOOTH_PERMISSION_REQUEST_CODE = 101
    }
}

package com.example.smarthelmet.navigation

import android.Manifest
import android.os.ParcelFileDescriptor
import java.io.IOException
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.smarthelmet.LocationService
import com.example.smarthelmet.MainActivity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import java.io.File
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NavigationJourneyTest {
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val origin = Coordinate(12.9765, 77.5924)
    private val turn = Coordinate(12.97691, 77.5924)
    private val fork = Coordinate(12.97691, 77.59281)
    private val arrival = Coordinate(12.97732, 77.59281)
    @Volatile private var locationCallback: LocationCallback? = null

    @Before fun installFixtures() {
        val packageName = instrumentation.targetContext.packageName
        instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.ACCESS_COARSE_LOCATION)
        instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        LocationService.locationUpdatesForTest = { locationCallback = it }
        LocationService.routingProviderForTest = object : RoutingProvider {
            override suspend fun routes(origin: Fix, destination: Destination, alternatives: Boolean): List<NavigationRoute> {
                if (destination.coordinate != arrival) throw IOException("Test route provider unavailable.")
                if (!alternatives) delay(3_000) // Keep the recalculation state visible to the test.
                val points = listOf(this@NavigationJourneyTest.origin, turn, fork, arrival)
                val first = points[0].distanceTo(turn)
                val second = turn.distanceTo(fork)
                val total = first + second + fork.distanceTo(arrival)
                return listOf(NavigationRoute(points, total, 54.0, listOf(
                    Maneuver(Direction.STRAIGHT, "Head north", 0.0, 0.0),
                    Maneuver(Direction.RIGHT, "Turn right onto Fixture Road", first, 18.0),
                    Maneuver(Direction.LEFT, "Turn left onto Fixture Avenue", first + second, 36.0),
                    Maneuver(Direction.ARRIVAL, "Arrive at your destination", total, 54.0)
                )))
            }
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun removeFixtures() {
        if (::scenario.isInitialized) scenario.close()
        instrumentation.runOnMainSync { instrumentation.targetContext.stopService(
            android.content.Intent(instrumentation.targetContext, LocationService::class.java)
        ) }
        LocationService.routingProviderForTest = null
        LocationService.locationUpdatesForTest = null
    }

    @Test fun routeGuidanceSurvivesBackgroundAndKeepsRecordingThroughArrival() {
        openPreview()
        tap("Raspberry Pi audio")
        waitForText("Pair the SmartHelmet Raspberry Pi and start its voice receiver. During a guided ride, the Pi speaks through its connected speaker.")
        tap("Done")
        screenshot("fixture-preview")
        click("START RIDE")
        emit(origin, 8f, 0f)
        waitForText("Turn right onto Fixture Road")
        screenshot("fixture-active")
        tap("Mute directions")
        awaitNode("Unmute directions") { it.contentDescription?.toString() == "Unmute directions" }
        tap("Unmute directions")

        scenario.moveToState(Lifecycle.State.CREATED)
        emit(Coordinate(12.97670, 77.5924), 8f, 0f)
        emit(turn, 8f, 0f)
        emit(Coordinate(12.97691, 77.59261), 8f, 90f)
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitForText("Turn left onto Fixture Avenue")
        screenshot("fixture-next-turn")

        emit(fork, 8f, 90f)
        emit(Coordinate(12.97712, 77.59281), 8f, 0f)
        emit(arrival, 6f, 0f)
        emit(arrival, 0f, null)
        waitForText("Arrived")
        screenshot("fixture-arrival")
        click("Continue ride")
        waitForText("Slide to stop")
        screenshot("fixture-free-ride")
        stopWithAccessibility()
        waitForText("Name your ride")
        val name = "Navigation QA ${SystemClock.elapsedRealtime()}"
        enterText(name)
        click("Save ride")
        waitForText("START RIDE")
        click("Ride history")
        waitForText(name)
        click("Delete $name")
        click("Close")

        click("START RIDE")
        waitForText("Slide to stop")
        stopWithAccessibility()
        waitForText("START RIDE")
    }

    @Test fun confidentWrongTurnRecalculatesWithoutStoppingTheRide() {
        openPreview()
        click("START RIDE")
        emit(origin, 8f, 0f)
        waitForText("Turn right onto Fixture Road")
        emit(Coordinate(12.97650, 77.59285), 11f, 90f)
        waitForText("Checking your position")
        SystemClock.sleep(1_650)
        emit(Coordinate(12.97650, 77.59302), 11f, 90f)
        SystemClock.sleep(1_650)
        emit(Coordinate(12.97650, 77.59317), 11f, 90f)
        waitForText("Recalculating route…")
        screenshot("fixture-recalculating")
        waitForText("Slide to stop")
    }

    @Test fun providerErrorAllowsRetryAndClearingDestination() {
        composeDestination("12.98, 77.60")
        waitForText("Test route provider unavailable.")
        screenshot("fixture-error")
        tap("Retry route")
        waitForText("Test route provider unavailable.")
        SystemClock.sleep(400)
        tap("Clear destination")
        waitForText("Where to?")
    }

    private fun openPreview() {
        composeDestination("${arrival.lat}, ${arrival.lon}")
        awaitNode { it.text?.contains("Driving") == true }
    }

    private fun composeDestination(coordinates: String) {
        click("Live Data")
        waitUntil { locationCallback != null }
        emit(origin, 0f, null)
        click("Where to?")
        enterText(coordinates)
        tap(coordinateLabel(requireNotNull(Coordinate.parse(coordinates))))
        waitForText("START RIDE")
    }

    private fun enterText(value: String) {
        val edit = awaitNode { it.isEditable }
        val input = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        check(edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
    }

    private fun stopWithAccessibility() {
        val slide = awaitNode("accessible stop ride control") {
            it.actionList.any { action -> action.label?.toString() == "Stop ride" }
        }
        val action = slide.actionList.first { it.label?.toString() == "Stop ride" }
        check(slide.performAction(action.id))
    }

    @Suppress("DEPRECATION")
    private fun emit(coordinate: Coordinate, speed: Float, heading: Float?) {
        instrumentation.runOnMainSync {
            val location = Location("instrumentation").apply {
                latitude = coordinate.lat
                longitude = coordinate.lon
                accuracy = 4f
                this.speed = speed
                if (heading != null) bearing = heading
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            }
            requireNotNull(locationCallback).onLocationResult(LocationResult.create(listOf(location)))
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(200)
    }

    private fun waitForText(value: String) {
        awaitNode(value) { it.text?.toString() == value }
    }

    private fun tap(label: String) {
        val node = awaitNode(label) { it.contentDescription?.toString() == label || it.text?.toString() == label }
        val bounds = Rect().also(node::getBoundsInScreen)
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(instrumentation.uiAutomation.injectInputEvent(event, true))
            event.recycle()
        }
    }

    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = awaitNode(label) {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }
        while (node != null) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            node = node.parent
        }
        error("No clickable node for $label")
    }

    private fun awaitNode(label: String = "input or route information",
        matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        waitUntil(label) {
            result = instrumentation.uiAutomation.rootInActiveWindow?.let { root -> find(root, matches) }
            result != null
        }
        return requireNotNull(result)
    }

    private fun find(node: AccessibilityNodeInfo, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (matches(node)) return node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { child -> find(child, matches)?.let { return it } }
        }
        return null
    }

    private fun waitUntil(label: String = "location callback", condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(120)
        }
        error("Timed out waiting for $label")
    }

    private fun screenshot(name: String) {
        SystemClock.sleep(500) // Let the native map and Compose finish drawing the current state.
        val directory = instrumentation.targetContext.getExternalFilesDir(null) ?: return
        val capture = instrumentation.uiAutomation.executeShellCommand("screencap -p")
        ParcelFileDescriptor.AutoCloseInputStream(capture).use { input ->
            File(directory, "$name.png").outputStream().use { output -> input.copyTo(output) }
        }
    }
}

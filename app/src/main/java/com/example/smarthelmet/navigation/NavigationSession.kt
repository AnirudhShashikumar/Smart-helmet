package com.example.smarthelmet.navigation

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owned by the location service. Commands and state publication run on the main dispatcher. */
class NavigationSession(
    private val scope: CoroutineScope,
    private val router: RoutingProvider,
    private val elapsedTime: () -> Long,
    private val wallTime: () -> Long,
    private val speak: (String) -> Unit,
    private val silence: () -> Unit
) {
    private val mutableState = MutableStateFlow<NavigationState>(NavigationState.Idle)
    val state = mutableState.asStateFlow()
    private var request: Job? = null
    private var tracker: RouteProgressTracker? = null
    private var announcements = AnnouncementScheduler()
    private var backoff = RerouteBackoff()
    private var lastAcceptedFix = -1L
    private var rerouteFailed = false

    fun plan(destination: Destination, fix: Fix?) {
        if (tracker != null || state.value is NavigationState.Arrived) return
        request?.cancel()
        if (fix == null || !fix.usable(elapsedTime())) {
            mutableState.value = NavigationState.WaitingForFix(destination)
            return
        }
        mutableState.value = NavigationState.Planning(destination)
        request = scope.launch {
            try {
                val routes = withContext(Dispatchers.Default) { router.routes(fix, destination, true) }
                if (routes.isEmpty()) error("No road route is available.")
                mutableState.value = NavigationState.Preview(RoutePlan(destination, routes))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.value = NavigationState.PlanError(destination,
                    (failure as? java.io.IOException)?.message ?: "Could not calculate a road route.")
            }
        }
    }

    fun choose(index: Int) {
        val preview = state.value as? NavigationState.Preview ?: return
        if (index in preview.plan.routes.indices) mutableState.value =
            NavigationState.Preview(preview.plan.copy(selected = index))
    }

    fun startProblem(fix: Fix?): String? {
        val selection = state.value.destination() ?: return null
        if (fix == null || !fix.usable(elapsedTime())) return "Waiting for an accurate phone location."
        val preview = state.value as? NavigationState.Preview ?: return "Wait for the route or clear the destination."
        if (fix.coordinate.distanceTo(preview.plan.route.geometry.first()) > 105) {
            plan(selection, fix)
            return "Route refreshed from your current location. Review it before starting."
        }
        return null
    }

    fun start(): Boolean {
        val preview = state.value as? NavigationState.Preview ?: return false
        request?.cancel()
        tracker = RouteProgressTracker(preview.plan.route)
        announcements = AnnouncementScheduler()
        backoff = RerouteBackoff()
        rerouteFailed = false
        lastAcceptedFix = -1
        mutableState.value = NavigationState.Active(preview.plan, null, NavigationState.Status.LOCATING)
        return true
    }

    suspend fun onFix(fix: Fix) {
        val current = state.value
        if (current is NavigationState.WaitingForFix && fix.usable(elapsedTime())) {
            plan(current.destination, fix)
            return
        }
        val active = current as? NavigationState.Active ?: return
        val currentTracker = tracker ?: return
        if (!fix.usable(elapsedTime())) {
            if (active.status != NavigationState.Status.REROUTING) locating(active)
            return
        }
        if (fix.elapsedMs <= lastAcceptedFix || active.status == NavigationState.Status.REROUTING) return
        lastAcceptedFix = fix.elapsedMs
        val update = withContext(Dispatchers.Default) { currentTracker.update(fix, wallTime()) }
        if (tracker !== currentTracker) return
        val progress = update.progress ?: return
        if (update.arrived) {
            mutableState.value = NavigationState.Arrived(active.plan)
            val arrival = progress.next.instruction
            speak(if (arrival.startsWith("Your destination")) "You have arrived. $arrival"
                else "You have arrived at your destination.")
            tracker = null
            return
        }
        if (update.shouldReroute && backoff.begin(elapsedTime())) {
            reroute(active.plan, fix)
            return
        }
        val status = when {
            progress.onCourse -> NavigationState.Status.GUIDING
            rerouteFailed -> NavigationState.Status.REROUTE_FAILED
            else -> NavigationState.Status.CHECKING_ROUTE
        }
        mutableState.value = active.copy(progress = progress, status = status)
        if (progress.onCourse) {
            rerouteFailed = false
            announcements.prompt(progress, fix.speed)?.let(speak)
        } else if (active.status == NavigationState.Status.GUIDING) {
            silence()
        }
    }

    fun checkLocation(fix: Fix?) {
        val active = state.value as? NavigationState.Active ?: return
        if (active.status != NavigationState.Status.REROUTING && fix?.usable(elapsedTime()) != true) locating(active)
    }

    private fun locating(active: NavigationState.Active) {
        if (active.status == NavigationState.Status.LOCATING) return
        silence()
        mutableState.value = active.copy(progress = null, status = NavigationState.Status.LOCATING)
    }

    private fun reroute(plan: RoutePlan, fix: Fix) {
        mutableState.value = NavigationState.Active(plan, null, NavigationState.Status.REROUTING)
        if (!rerouteFailed) speak("Recalculating route.")
        request = scope.launch {
            try {
                val routes = withContext(Dispatchers.Default) { router.routes(fix, plan.destination, false) }
                val newPlan = RoutePlan(plan.destination, routes)
                tracker = RouteProgressTracker(newPlan.route)
                announcements = AnnouncementScheduler()
                rerouteFailed = false
                backoff.accepted()
                mutableState.value = NavigationState.Active(newPlan, null, NavigationState.Status.LOCATING)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                rerouteFailed = true
                backoff.failed(elapsedTime())
                mutableState.value = NavigationState.Active(plan, null, NavigationState.Status.REROUTE_FAILED)
            }
        }
    }

    fun end() {
        request?.cancel()
        request = null
        tracker = null
        silence()
        mutableState.value = NavigationState.Idle
    }
}

package com.ntwey.minimap.ui

import com.ntwey.minimap.data.routing.LatLon
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.routing.WalkRouter
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.TurnCue
import com.ntwey.minimap.location.TurnHapticDeduplicator
import com.ntwey.minimap.location.TurnNavigationEngine

internal data class RouteGuidanceResult(
    val route: WalkRoute,
    val bearingDegrees: Float,
    val upcomingTurn: TurnCue?,
    val shouldTriggerTurnHaptic: Boolean,
)

/**
 * Encapsulates on-route reuse vs full A* reroute decisions and turn-by-turn haptic deduplication
 * previously embedded in `MinimapViewModel` (P2).
 *
 * Confined to the controller's Main-thread scope.
 */
internal class RouteGuidanceEngine(
    private val offRouteRerouteMeters: Double = OFF_ROUTE_REROUTE_M,
    private val periodicRerouteMeters: Double = PERIODIC_REROUTE_M,
) {
    private val turnDeduplicator = TurnHapticDeduplicator()
    private var lastRoutedPoiId: String? = null
    private var lastRoutedLat: Double = Double.NaN
    private var lastRoutedLon: Double = Double.NaN

    fun reset() {
        lastRoutedPoiId = null
        lastRoutedLat = Double.NaN
        lastRoutedLon = Double.NaN
        turnDeduplicator.reset()
    }

    /**
     * If the walker is still on the active street route and hasn't drifted past reroute thresholds,
     * returns an immediately advanced [RouteGuidanceResult] without spinning up A* search.
     */
    fun tryAdvanceExistingRoute(
        start: LatLon,
        targetId: String,
        existing: WalkRoute?,
        forceFull: Boolean,
    ): RouteGuidanceResult? {
        if (forceFull ||
            existing == null ||
            !existing.isStreetRouted ||
            lastRoutedPoiId != targetId ||
            lastRoutedLat.isNaN()
        ) {
            return null
        }

        val movedMeters = MercatorMath.haversineMeters(lastRoutedLat, lastRoutedLon, start.lat, start.lon)
        val offRouteMeters = WalkRouter.distanceToRouteMeters(start, existing)
        if (offRouteMeters > offRouteRerouteMeters || movedMeters > periodicRerouteMeters) {
            return null
        }

        val advanced = WalkRouter.advanceRouteFrom(start, existing)
        val bearing = WalkRouter.nextGuidanceBearing(start, advanced)
        return evaluateTurn(advanced, bearing)
    }

    /**
     * Records a freshly computed full A* route origin and returns its turn/haptic evaluation.
     */
    fun recordComputedRoute(
        start: LatLon,
        targetId: String,
        route: WalkRoute,
        bearingDegrees: Float,
    ): RouteGuidanceResult {
        lastRoutedPoiId = targetId
        lastRoutedLat = start.lat
        lastRoutedLon = start.lon
        return evaluateTurn(route, bearingDegrees)
    }

    private fun evaluateTurn(route: WalkRoute, bearingDegrees: Float): RouteGuidanceResult {
        val turnCue = TurnNavigationEngine.detectUpcomingTurn(route)
        val shouldAlert = turnCue != null && turnDeduplicator.shouldAlert(turnCue)
        return RouteGuidanceResult(
            route = route,
            bearingDegrees = bearingDegrees,
            upcomingTurn = turnCue,
            shouldTriggerTurnHaptic = shouldAlert,
        )
    }

    companion object {
        const val OFF_ROUTE_REROUTE_M = 25.0
        const val PERIODIC_REROUTE_M = 50.0
    }
}

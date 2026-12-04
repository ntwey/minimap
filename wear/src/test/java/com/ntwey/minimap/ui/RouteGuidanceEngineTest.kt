package com.ntwey.minimap.ui

import com.ntwey.minimap.data.routing.LatLon
import com.ntwey.minimap.data.routing.WalkRoute
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RouteGuidanceEngineTest {

    private val streetRoute = WalkRoute(
        points = listOf(
            LatLon(46.9480, 7.4474),
            LatLon(46.9485, 7.4474),
            LatLon(46.9490, 7.4474),
        ),
        totalDistanceMeters = 111.0,
        isStreetRouted = true,
    )

    @Test
    fun reusesStreetRouteWhileOnRouteAndForcesRerouteWhenOffRouteOrTargetChanges() {
        val engine = RouteGuidanceEngine()
        val origin = LatLon(46.9480, 7.4474)

        // No prior route recorded -> requires full computation
        assertNull(engine.tryAdvanceExistingRoute(origin, "poi_1", streetRoute, forceFull = false))

        // Record freshly computed route
        engine.recordComputedRoute(origin, "poi_1", streetRoute, bearingDegrees = 0f)

        // Small step along route -> reuses route without full A*
        val onRouteStep = LatLon(46.9482, 7.4474)
        assertNotNull(engine.tryAdvanceExistingRoute(onRouteStep, "poi_1", streetRoute, forceFull = false))

        // forceFull = true -> forces full recompute
        assertNull(engine.tryAdvanceExistingRoute(onRouteStep, "poi_1", streetRoute, forceFull = true))

        // Different target POI -> forces full recompute
        assertNull(engine.tryAdvanceExistingRoute(onRouteStep, "poi_2", streetRoute, forceFull = false))

        // Far off-route (> 35 m east) -> forces full recompute
        val offRoute = LatLon(46.9482, 7.4485)
        assertNull(engine.tryAdvanceExistingRoute(offRoute, "poi_1", streetRoute, forceFull = false))

        // After reset -> requires full recompute
        engine.reset()
        assertNull(engine.tryAdvanceExistingRoute(onRouteStep, "poi_1", streetRoute, forceFull = false))
    }
}

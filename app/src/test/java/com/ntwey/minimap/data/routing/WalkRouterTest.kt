package com.ntwey.minimap.data.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkRouterTest {

    @Test
    fun findsStreetDetourAroundRiverInsteadOfStraightLine() {
        // Imagine a river running West-East at lat 46.9485:
        // Start is South-West (node 0), Goal is North-West (node 3),
        // with the only bridge on the East side (node 1 -> node 2).
        // Straight line is North (0°), but walking route must head East first (90°)!
        val json = """
            {
              "nodes": [
                [46.9480, 7.4470],
                [46.9480, 7.4490],
                [46.9490, 7.4490],
                [46.9490, 7.4470]
              ],
              "edges": [
                [0, 1, 152],
                [1, 2, 111],
                [2, 3, 152]
              ]
            }
        """.trimIndent()

        val graph = WalkGraph.fromJson(json)
        val start = LatLon(46.9480, 7.4470)
        val goal = LatLon(46.9490, 7.4470)

        val route = WalkRouter.findRoute(graph, start, goal)
        assertTrue(route.isStreetRouted)
        // Walking distance along the 3-edge bridge detour (~415 m), much longer than 111 m crow-flies
        assertEquals(415.0, route.totalDistanceMeters, 5.0)

        // Immediate street guidance should point EAST (~90°), NOT crow-flies NORTH (0°)!
        val bearing = WalkRouter.nextGuidanceBearing(start, route)
        assertEquals(90f, bearing, 3f)
    }

    @Test
    fun fallsBackToDirectLineWhenGraphIsMissing() {
        val start = LatLon(46.9480, 7.4470)
        val goal = LatLon(46.9490, 7.4470)

        val route = WalkRouter.findRoute(null, start, goal)
        assertFalse(route.isStreetRouted)
        assertEquals(2, route.points.size)
        assertTrue(route.totalDistanceMeters in 105.0..118.0)
        assertEquals(0f, WalkRouter.nextGuidanceBearing(start, route), 1f)
    }
}

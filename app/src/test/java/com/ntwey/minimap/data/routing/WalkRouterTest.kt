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
    fun snapsToMidEdgeWithoutPointingBackwardsOnLongBlock() {
        // Long 152 m East-West street: node 0 (west) --152m--> node 1 (east) --111m--> node 2 (north)
        // Walker is only 35 m east of node 0 (closer to node 0 behind them than node 1 ahead!).
        // Old node-snapping pointed WEST (270°); edge-snapping MUST point forward EAST (90°).
        val json = """
            {
              "nodes": [
                [46.9480, 7.4470],
                [46.9480, 7.4490],
                [46.9490, 7.4490]
              ],
              "edges": [
                [0, 1, 152],
                [1, 2, 111]
              ]
            }
        """.trimIndent()

        val graph = WalkGraph.fromJson(json)
        val start = LatLon(46.9480, 7.44745) // ~34 m east of node 0, ~118 m west of node 1
        val goal = LatLon(46.9490, 7.4490)

        val route = WalkRouter.findRoute(graph, start, goal)
        assertTrue(route.isStreetRouted)
        // Remaining distance should be ~118 + 111 = 229 m (NOT 34 + 152 + 111 = 297 m!)
        assertEquals(229.0, route.totalDistanceMeters, 8.0)

        val bearing = WalkRouter.nextGuidanceBearing(start, route)
        assertEquals(90f, bearing, 3f)
    }

    @Test
    fun handlesSameEdgeStartAndGoalDirectly() {
        val json = """
            {
              "nodes": [
                [46.9480, 7.4470],
                [46.9480, 7.4490]
              ],
              "edges": [
                [0, 1, 152]
              ]
            }
        """.trimIndent()

        val graph = WalkGraph.fromJson(json)
        val start = LatLon(46.9480, 7.4474)
        val goal = LatLon(46.9480, 7.4484) // ~76 m east along the same street

        val route = WalkRouter.findRoute(graph, start, goal)
        assertTrue(route.isStreetRouted)
        assertEquals(76.0, route.totalDistanceMeters, 4.0)
        assertEquals(90f, WalkRouter.nextGuidanceBearing(start, route), 2f)
    }

    @Test
    fun parsesScientificNotationCoordinatesNearZero() {
        val json = """
            {
              "nodes": [
                [1.5e-05, -2.5e-05],
                [1.5e-05, 1.0e-03]
              ],
              "edges": [
                [0, 1, 114]
              ]
            }
        """.trimIndent()

        val graph = WalkGraph.fromJson(json)
        assertEquals(2, graph.nodeCount)
        assertEquals(0.000015, graph.nodeLats[0], 1e-9)
        assertEquals(-0.000025, graph.nodeLons[0], 1e-9)
        assertEquals(0.001, graph.nodeLons[1], 1e-9)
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

    @Test
    fun stopsImmediatelyWhenCancelled() {
        val json = """
            {
              "nodes": [
                [46.9480, 7.4470],
                [46.9480, 7.4490],
                [46.9490, 7.4490]
              ],
              "edges": [
                [0, 1, 152],
                [1, 2, 111]
              ]
            }
        """.trimIndent()
        val graph = WalkGraph.fromJson(json)
        val route = WalkRouter.findRoute(
            graph = graph,
            start = LatLon(46.9480, 7.4470),
            goal = LatLon(46.9490, 7.4490),
            isCancelled = { true },
        )
        assertFalse(route.isStreetRouted)
    }

    @Test
    fun parsesLarge2MbWalkGraphQuickly() {
        val nodeCount = 50_000
        val sb = StringBuilder(2_000_000)
        sb.append("{\"nodes\":[")
        for (i in 0 until nodeCount) {
            if (i > 0) sb.append(',')
            sb.append('[')
            sb.append(46.92 + (i % 500) * 0.0001)
            sb.append(',')
            sb.append(7.42 + (i / 500) * 0.0007)
            sb.append(']')
        }
        sb.append("],\"edges\":[")
        for (i in 0 until nodeCount - 1) {
            if (i > 0) sb.append(',')
            sb.append('[').append(i).append(',').append(i + 1).append(",12]")
        }
        sb.append("]}")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        assertTrue("Expected ~2 MB fixture, got ${bytes.size}", bytes.size > 1_500_000)

        val t0 = System.nanoTime()
        val graph = WalkGraph.fromUtf8Bytes(bytes)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals(nodeCount, graph.nodeCount)
        assertEquals(46.92, graph.nodeLats[0], 1e-6)
        assertEquals(7.42, graph.nodeLons[0], 1e-6)
        assertTrue("Expected fast <1000ms parse of 2 MB graph, took ${elapsedMs}ms", elapsedMs < 1000L)
    }
}

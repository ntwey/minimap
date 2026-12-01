package com.ntwey.minimap.data.routing

import com.ntwey.minimap.data.tiles.MercatorMath
import java.util.PriorityQueue

data class WalkRoute(
    val points: List<LatLon>,
    val totalDistanceMeters: Double,
    val isStreetRouted: Boolean,
)

/**
 * Offline A* pedestrian pathfinder running directly on the Pixel Watch 3.
 * Guides the walker along actual streets, footpaths, and bridges toward an interested '?' POI.
 */
object WalkRouter {

    private data class QueueEntry(val node: Int, val fScore: Double) : Comparable<QueueEntry> {
        override fun compareTo(other: QueueEntry): Int = fScore.compareTo(other.fScore)
    }

    /**
     * Compute a walking route from [start] to [goal] on [graph].
     * Falls back cleanly to a direct line if no graph is loaded or if start/goal are disconnected.
     */
    fun findRoute(
        graph: WalkGraph?,
        start: LatLon,
        goal: LatLon,
    ): WalkRoute {
        val directDist = MercatorMath.haversineMeters(start.lat, start.lon, goal.lat, goal.lon)
        if (graph == null || graph.nodeCount == 0 || directDist < 20.0) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        val startNode = graph.findNearestNode(start.lat, start.lon)
        val goalNode = graph.findNearestNode(goal.lat, goal.lon)
        if (startNode == -1 || goalNode == -1) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        if (startNode == goalNode) {
            val pt = graph.nodeLatLon(startNode)
            val total = MercatorMath.haversineMeters(start.lat, start.lon, pt.lat, pt.lon) +
                MercatorMath.haversineMeters(pt.lat, pt.lon, goal.lat, goal.lon)
            return WalkRoute(
                points = listOf(start, pt, goal),
                totalDistanceMeters = total,
                isStreetRouted = true,
            )
        }

        val n = graph.nodeCount
        val gScore = DoubleArray(n) { Double.POSITIVE_INFINITY }
        val cameFrom = IntArray(n) { -1 }
        val closed = BooleanArray(n)

        val goalLat = graph.nodeLats[goalNode]
        val goalLon = graph.nodeLons[goalNode]

        gScore[startNode] = 0.0
        val open = PriorityQueue<QueueEntry>()
        open.add(
            QueueEntry(
                node = startNode,
                fScore = MercatorMath.haversineMeters(
                    graph.nodeLats[startNode],
                    graph.nodeLons[startNode],
                    goalLat,
                    goalLon,
                ),
            )
        )

        var reachedGoal = false
        while (open.isNotEmpty()) {
            val current = open.poll()?.node ?: break
            if (closed[current]) continue
            if (current == goalNode) {
                reachedGoal = true
                break
            }
            closed[current] = true

            val startEdge = graph.adjOffsets[current]
            val endEdge = graph.adjOffsets[current + 1]
            val currG = gScore[current]

            for (edgeIdx in startEdge until endEdge) {
                val neighbor = graph.adjNeighbors[edgeIdx]
                if (closed[neighbor]) continue

                val tentativeG = currG + graph.adjWeightsMeters[edgeIdx]
                if (tentativeG < gScore[neighbor]) {
                    cameFrom[neighbor] = current
                    gScore[neighbor] = tentativeG
                    val h = MercatorMath.haversineMeters(
                        graph.nodeLats[neighbor],
                        graph.nodeLons[neighbor],
                        goalLat,
                        goalLon,
                    )
                    open.add(QueueEntry(neighbor, tentativeG + h))
                }
            }
        }

        if (!reachedGoal) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        // Reconstruct path from goalNode back to startNode
        val nodePath = ArrayList<LatLon>()
        var curr = goalNode
        while (curr != -1) {
            nodePath.add(graph.nodeLatLon(curr))
            curr = cameFrom[curr]
        }
        nodePath.reverse()

        // Connect exact player position and exact POI position cleanly to the snapped street path
        val fullPoints = ArrayList<LatLon>(nodePath.size + 2)
        fullPoints.add(start)
        fullPoints.addAll(nodePath)
        fullPoints.add(goal)

        val snapStartDist = MercatorMath.haversineMeters(
            start.lat, start.lon, nodePath.first().lat, nodePath.first().lon
        )
        val snapGoalDist = MercatorMath.haversineMeters(
            nodePath.last().lat, nodePath.last().lon, goal.lat, goal.lon
        )

        return WalkRoute(
            points = fullPoints,
            totalDistanceMeters = snapStartDist + gScore[goalNode] + snapGoalDist,
            isStreetRouted = true,
        )
    }

    /**
     * Compute the immediate walking bearing along [route] by looking ~20 m ahead on the street path
     * (so the user gets the next street direction rather than crow-flies bearing through buildings).
     */
    fun nextGuidanceBearing(
        current: LatLon,
        route: WalkRoute,
        lookaheadMeters: Double = 22.0,
    ): Float {
        if (route.points.size < 2) return 0f

        var accumulated = 0.0
        var target = route.points.last()
        var prev = current

        for (i in 1 until route.points.size) {
            val next = route.points[i]
            val segDist = MercatorMath.haversineMeters(prev.lat, prev.lon, next.lat, next.lon)
            accumulated += segDist
            if (accumulated >= lookaheadMeters) {
                target = next
                break
            }
            prev = next
        }

        return MercatorMath.bearingDegrees(current.lat, current.lon, target.lat, target.lon)
    }
}

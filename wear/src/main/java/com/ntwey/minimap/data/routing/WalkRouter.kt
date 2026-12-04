package com.ntwey.minimap.data.routing

import com.ntwey.minimap.data.tiles.MercatorMath
import java.util.PriorityQueue
import kotlin.math.cos
import kotlin.math.sqrt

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
     * Snaps both [start] and [goal] onto their closest street segments (seeding A* from both
     * segment endpoints) so long blocks never produce backwards U-turn guidance arrows.
     * Supports cooperative cancellation via [isCancelled].
     */
    fun findRoute(
        graph: WalkGraph?,
        start: LatLon,
        goal: LatLon,
        isCancelled: () -> Boolean = { false },
    ): WalkRoute {
        val directDist = MercatorMath.haversineMeters(start.lat, start.lon, goal.lat, goal.lon)
        if (graph == null || graph.nodeCount == 0 || directDist < 20.0) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        val startSnap = graph.findNearestEdge(start.lat, start.lon)
        val goalSnap = graph.findNearestEdge(goal.lat, goal.lon)
        if (startSnap == null || goalSnap == null) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        // Fast path: start and goal lie on the exact same street edge -> walk directly along it
        val sameEdge = (startSnap.u == goalSnap.u && startSnap.v == goalSnap.v) ||
            (startSnap.u == goalSnap.v && startSnap.v == goalSnap.u)
        if (sameEdge) {
            val pts = buildCleanPolyline(listOf(start, startSnap.projected, goalSnap.projected, goal))
            return WalkRoute(
                points = pts,
                totalDistanceMeters = polylineLengthMeters(pts),
                isStreetRouted = true,
            )
        }

        val n = graph.nodeCount
        val gScore = DoubleArray(n) { Double.POSITIVE_INFINITY }
        val cameFrom = IntArray(n) { -1 }
        val closed = BooleanArray(n)

        val goalProjLat = goalSnap.projected.lat
        val goalProjLon = goalSnap.projected.lon

        val open = PriorityQueue<QueueEntry>()
        fun seedStart(node: Int, initialG: Double) {
            if (initialG < gScore[node]) {
                gScore[node] = initialG
                val h = MercatorMath.haversineMeters(
                    graph.nodeLats[node],
                    graph.nodeLons[node],
                    goalProjLat,
                    goalProjLon,
                )
                open.add(QueueEntry(node, initialG + h))
            }
        }
        seedStart(startSnap.u, startSnap.distToUMeters)
        if (startSnap.v != startSnap.u) {
            seedStart(startSnap.v, startSnap.distToVMeters)
        }

        var bestGoalNode = -1
        var bestGraphTotal = Double.POSITIVE_INFINITY
        var iterations = 0

        while (open.isNotEmpty()) {
            if ((iterations++ and 63) == 0 && isCancelled()) {
                return WalkRoute(
                    points = listOf(start, goal),
                    totalDistanceMeters = directDist,
                    isStreetRouted = false,
                )
            }

            val top = open.poll() ?: break
            // Once the lowest possible fScore exceeds our best complete path to goalSnap, we're optimal
            if (top.fScore >= bestGraphTotal) break

            val current = top.node
            if (closed[current]) continue
            closed[current] = true

            val currG = gScore[current]
            if (current == goalSnap.u) {
                val total = currG + goalSnap.distToUMeters
                if (total < bestGraphTotal) {
                    bestGraphTotal = total
                    bestGoalNode = current
                }
            }
            if (current == goalSnap.v) {
                val total = currG + goalSnap.distToVMeters
                if (total < bestGraphTotal) {
                    bestGraphTotal = total
                    bestGoalNode = current
                }
            }

            val startEdge = graph.adjOffsets[current]
            val endEdge = graph.adjOffsets[current + 1]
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
                        goalProjLat,
                        goalProjLon,
                    )
                    if (tentativeG + h < bestGraphTotal) {
                        open.add(QueueEntry(neighbor, tentativeG + h))
                    }
                }
            }
        }

        if (bestGoalNode == -1) {
            return WalkRoute(
                points = listOf(start, goal),
                totalDistanceMeters = directDist,
                isStreetRouted = false,
            )
        }

        // Reconstruct path from bestGoalNode back to whichever start endpoint won
        val nodePath = ArrayList<LatLon>()
        var curr = bestGoalNode
        while (curr != -1) {
            nodePath.add(graph.nodeLatLon(curr))
            curr = cameFrom[curr]
        }
        nodePath.reverse()

        val rawPoints = ArrayList<LatLon>(nodePath.size + 4)
        rawPoints.add(start)
        rawPoints.add(startSnap.projected)
        rawPoints.addAll(nodePath)
        rawPoints.add(goalSnap.projected)
        rawPoints.add(goal)

        val cleanPoints = buildCleanPolyline(rawPoints)
        return WalkRoute(
            points = cleanPoints,
            totalDistanceMeters = startSnap.distanceToEdgeMeters + bestGraphTotal + goalSnap.distanceToEdgeMeters,
            isStreetRouted = true,
        )
    }

    /**
     * Compute the immediate walking bearing along [route] by interpolating ~[lookaheadMeters]
     * ahead along the polyline (giving smooth street direction even on long straight blocks).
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
            if (accumulated + segDist >= lookaheadMeters && segDist > 0.1) {
                val frac = ((lookaheadMeters - accumulated) / segDist).coerceIn(0.0, 1.0)
                target = LatLon(
                    lat = prev.lat + (next.lat - prev.lat) * frac,
                    lon = prev.lon + (next.lon - prev.lon) * frac,
                )
                break
            }
            accumulated += segDist
            prev = next
        }

        return MercatorMath.bearingDegrees(current.lat, current.lon, target.lat, target.lon)
    }

    /**
     * Minimum perpendicular distance in meters from [point] to any segment in [route].
     * Used to avoid rerunning full A* while the walker is still right on the active street path.
     */
    fun distanceToRouteMeters(point: LatLon, route: WalkRoute): Double {
        val pts = route.points
        if (pts.isEmpty()) return Double.POSITIVE_INFINITY
        if (pts.size == 1) return MercatorMath.haversineMeters(point.lat, point.lon, pts[0].lat, pts[0].lon)

        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(point.lat)).coerceAtLeast(0.01)
        var best = Double.POSITIVE_INFINITY

        for (i in 1 until pts.size) {
            val a = pts[i - 1]
            val b = pts[i]
            val ax = (a.lon - point.lon) * mPerDegLon
            val ay = (a.lat - point.lat) * mPerDegLat
            val bx = (b.lon - point.lon) * mPerDegLon
            val by = (b.lat - point.lat) * mPerDegLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq <= 1e-9) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + dx * t
            val cy = ay + dy * t
            val dist = sqrt(cx * cx + cy * cy)
            if (dist < best) best = dist
        }
        return best
    }

    /**
     * Advance an existing [route] to start at [current] without re-running A*, trimming segments
     * already behind the walker and updating the remaining distance smoothly.
     */
    fun advanceRouteFrom(current: LatLon, route: WalkRoute): WalkRoute {
        val pts = route.points
        if (pts.size < 2) return route

        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(current.lat)).coerceAtLeast(0.01)

        var bestSegIdx = 0
        var bestDist = Double.POSITIVE_INFINITY
        var bestProj = pts[0]

        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val ax = (a.lon - current.lon) * mPerDegLon
            val ay = (a.lat - current.lat) * mPerDegLat
            val bx = (b.lon - current.lon) * mPerDegLon
            val by = (b.lat - current.lat) * mPerDegLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq <= 1e-9) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + dx * t
            val cy = ay + dy * t
            val dist = sqrt(cx * cx + cy * cy)
            if (dist < bestDist) {
                bestDist = dist
                bestSegIdx = i
                bestProj = LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
            }
        }

        val remaining = ArrayList<LatLon>(pts.size - bestSegIdx + 2)
        remaining.add(current)
        remaining.add(bestProj)
        for (i in (bestSegIdx + 1) until pts.size) {
            remaining.add(pts[i])
        }
        val clean = buildCleanPolyline(remaining)
        return WalkRoute(
            points = clean,
            totalDistanceMeters = polylineLengthMeters(clean),
            isStreetRouted = route.isStreetRouted,
        )
    }

    private fun buildCleanPolyline(raw: List<LatLon>): List<LatLon> {
        if (raw.size <= 2) return raw
        val out = ArrayList<LatLon>(raw.size)
        out.add(raw.first())
        for (i in 1 until raw.size) {
            val prev = out.last()
            val pt = raw[i]
            val isLast = i == raw.lastIndex
            if (isLast || MercatorMath.haversineMeters(prev.lat, prev.lon, pt.lat, pt.lon) >= 1.0) {
                out.add(pt)
            }
        }
        return out
    }

    private fun polylineLengthMeters(pts: List<LatLon>): Double {
        var sum = 0.0
        for (i in 1 until pts.size) {
            sum += MercatorMath.haversineMeters(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        }
        return sum
    }
}

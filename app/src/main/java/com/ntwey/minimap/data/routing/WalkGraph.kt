package com.ntwey.minimap.data.routing

import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class LatLon(val lat: Double, val lon: Double)

/**
 * Projection of an arbitrary GPS coordinate onto the closest walkable street segment `(u, v)`.
 */
data class EdgeSnap(
    val u: Int,
    val v: Int,
    val projected: LatLon,
    val distanceToEdgeMeters: Double,
    val distToUMeters: Double,
    val distToVMeters: Double,
)

/**
 * Compact, GC-friendly offline pedestrian street graph loaded from `<city>_walk_graph.json`.
 * Uses flat CSR (Compressed Sparse Row) arrays for fast on-watch A* routing.
 */
class WalkGraph(
    val nodeLats: DoubleArray,
    val nodeLons: DoubleArray,
    val adjOffsets: IntArray,
    val adjNeighbors: IntArray,
    val adjWeightsMeters: IntArray,
) {
    val nodeCount: Int get() = nodeLats.size

    fun nodeLatLon(index: Int): LatLon = LatLon(nodeLats[index], nodeLons[index])

    /**
     * Find the nearest walkable graph vertex within [maxSnapMeters], or -1 if none is close enough.
     */
    fun findNearestNode(lat: Double, lon: Double, maxSnapMeters: Double = 350.0): Int {
        if (nodeCount == 0) return -1
        var bestIdx = -1
        var bestDist = maxSnapMeters
        // Coarse degree pre-filter (~111 km/deg) avoids trig for far-away nodes
        val maxDegLat = (maxSnapMeters / 111_000.0) * 1.4
        val maxDegLon = maxDegLat * 2.5

        for (i in 0 until nodeCount) {
            val nLat = nodeLats[i]
            if (abs(nLat - lat) > maxDegLat) continue
            val nLon = nodeLons[i]
            if (abs(nLon - lon) > maxDegLon) continue

            val dist = MercatorMath.haversineMeters(lat, lon, nLat, nLon)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    /**
     * Project `(lat, lon)` onto the nearest walkable street edge within [maxSnapMeters].
     * Snapping to edges rather than raw vertices prevents backwards U-turn arrows on long blocks.
     */
    fun findNearestEdge(lat: Double, lon: Double, maxSnapMeters: Double = 350.0): EdgeSnap? {
        if (nodeCount == 0) return null

        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        val maxDegLat = (maxSnapMeters / 111_000.0) * 1.4
        val maxDegLon = maxDegLat * 2.5

        var bestU = -1
        var bestV = -1
        var bestProjLat = lat
        var bestProjLon = lon
        var bestDist = maxSnapMeters
        var bestT = 0.0
        var bestEdgeWeight = 0.0

        for (u in 0 until nodeCount) {
            val uLat = nodeLats[u]
            val uLon = nodeLons[u]
            val startEdge = adjOffsets[u]
            val endEdge = adjOffsets[u + 1]

            for (edgeIdx in startEdge until endEdge) {
                val v = adjNeighbors[edgeIdx]
                // Visit each undirected edge once
                if (v <= u) continue

                val vLat = nodeLats[v]
                val vLon = nodeLons[v]

                // Fast bounding-box rejection before any projection math
                if (lat < min(uLat, vLat) - maxDegLat || lat > max(uLat, vLat) + maxDegLat) continue
                if (lon < min(uLon, vLon) - maxDegLon || lon > max(uLon, vLon) + maxDegLon) continue

                val ax = (uLon - lon) * mPerDegLon
                val ay = (uLat - lat) * mPerDegLat
                val bx = (vLon - lon) * mPerDegLon
                val by = (vLat - lat) * mPerDegLat
                val dx = bx - ax
                val dy = by - ay
                val lenSq = dx * dx + dy * dy
                val t = if (lenSq <= 1e-9) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
                val cx = ax + dx * t
                val cy = ay + dy * t
                val dist = sqrt(cx * cx + cy * cy)

                if (dist < bestDist) {
                    bestDist = dist
                    bestU = u
                    bestV = v
                    bestT = t
                    bestProjLat = uLat + (vLat - uLat) * t
                    bestProjLon = uLon + (vLon - uLon) * t
                    bestEdgeWeight = adjWeightsMeters[edgeIdx].toDouble()
                }
            }
        }

        if (bestU == -1) {
            val fallback = findNearestNode(lat, lon, maxSnapMeters)
            if (fallback == -1) return null
            val pt = nodeLatLon(fallback)
            val d = MercatorMath.haversineMeters(lat, lon, pt.lat, pt.lon)
            return EdgeSnap(
                u = fallback,
                v = fallback,
                projected = pt,
                distanceToEdgeMeters = d,
                distToUMeters = 0.0,
                distToVMeters = 0.0,
            )
        }

        val edgeLen = bestEdgeWeight.coerceAtLeast(1.0)
        return EdgeSnap(
            u = bestU,
            v = bestV,
            projected = LatLon(bestProjLat, bestProjLon),
            distanceToEdgeMeters = bestDist,
            distToUMeters = edgeLen * bestT,
            distToVMeters = edgeLen * (1.0 - bestT),
        )
    }

    companion object {
        // Supports standard decimals and scientific notation (e.g. 1.2e-05 near 0 deg lat/lon)
        private val NUMBER_REGEX = Regex("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?")

        /**
         * Parse `{"nodes":[[lat,lon],...],"edges":[[u,v,dist_m],...]}` produced by `tools/build_walk_graph.py`.
         * Pure Kotlin parser avoids `org.json` object allocations on the watch and works in JVM unit tests.
         */
        fun fromJson(rawJson: String): WalkGraph {
            val nodesSection = extractArraySection(rawJson, "\"nodes\"")
                ?: throw IllegalArgumentException("walk_graph.json missing 'nodes' array")
            val edgesSection = extractArraySection(rawJson, "\"edges\"")
                ?: throw IllegalArgumentException("walk_graph.json missing 'edges' array")

            val nodeNumbers = NUMBER_REGEX.findAll(nodesSection).map { it.value.toDouble() }.toList()
            val n = nodeNumbers.size / 2
            val lats = DoubleArray(n)
            val lons = DoubleArray(n)
            for (i in 0 until n) {
                lats[i] = nodeNumbers[i * 2]
                lons[i] = nodeNumbers[i * 2 + 1]
            }

            val edgeNumbers = NUMBER_REGEX.findAll(edgesSection).map { it.value.toDouble().toInt() }.toList()
            val edgeCount = edgeNumbers.size / 3
            val degree = IntArray(n)
            val edgeU = IntArray(edgeCount)
            val edgeV = IntArray(edgeCount)
            val edgeW = IntArray(edgeCount)
            var validEdges = 0

            for (i in 0 until edgeCount) {
                val u = edgeNumbers[i * 3]
                val v = edgeNumbers[i * 3 + 1]
                val w = edgeNumbers[i * 3 + 2].coerceAtLeast(1)
                if (u in 0 until n && v in 0 until n && u != v) {
                    edgeU[validEdges] = u
                    edgeV[validEdges] = v
                    edgeW[validEdges] = w
                    degree[u]++
                    degree[v]++
                    validEdges++
                }
            }

            val offsets = IntArray(n + 1)
            for (i in 0 until n) {
                offsets[i + 1] = offsets[i] + degree[i]
            }

            val totalDirected = offsets[n]
            val neighbors = IntArray(totalDirected)
            val weights = IntArray(totalDirected)
            val cursor = offsets.copyOf(n)

            for (i in 0 until validEdges) {
                val u = edgeU[i]
                val v = edgeV[i]
                val w = edgeW[i]

                val posU = cursor[u]++
                neighbors[posU] = v
                weights[posU] = w

                val posV = cursor[v]++
                neighbors[posV] = u
                weights[posV] = w
            }

            return WalkGraph(
                nodeLats = lats,
                nodeLons = lons,
                adjOffsets = offsets,
                adjNeighbors = neighbors,
                adjWeightsMeters = weights,
            )
        }

        private fun extractArraySection(json: String, key: String): String? {
            val keyIdx = json.indexOf(key)
            if (keyIdx < 0) return null
            val openIdx = json.indexOf('[', startIndex = keyIdx + key.length)
            if (openIdx < 0) return null

            var depth = 0
            for (i in openIdx until json.length) {
                when (json[i]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return json.substring(openIdx, i + 1)
                    }
                }
            }
            return null
        }
    }
}

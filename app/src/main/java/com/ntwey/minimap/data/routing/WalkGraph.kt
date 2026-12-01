package com.ntwey.minimap.data.routing

import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.abs

data class LatLon(val lat: Double, val lon: Double)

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

    companion object {
        private val NUMBER_REGEX = Regex("-?\\d+(?:\\.\\d+)?")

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

            val edgeNumbers = NUMBER_REGEX.findAll(edgesSection).map { it.value.toInt() }.toList()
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

package com.ntwey.minimap.data.routing

import com.ntwey.minimap.data.tiles.MercatorMath
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
        /** Cap walk-graph JSON file size to 24 MB to protect watch heap against malformed inputs (S3). */
        const val MAX_GRAPH_FILE_BYTES = 24L * 1024L * 1024L

        private val NODES_KEY = "\"nodes\"".toByteArray(Charsets.US_ASCII)
        private val EDGES_KEY = "\"edges\"".toByteArray(Charsets.US_ASCII)

        fun fromFile(file: File): WalkGraph {
            val size = file.length()
            require(size in 1L..MAX_GRAPH_FILE_BYTES) {
                "walk_graph file size ($size B) exceeds safe limit ($MAX_GRAPH_FILE_BYTES B)"
            }
            return fromUtf8Bytes(file.readBytes())
        }

        /**
         * Parse `{"nodes":[[lat,lon],...],"edges":[[u,v,dist_m],...]}` produced by `tools/build_walk_graph.py`.
         */
        fun fromJson(rawJson: String): WalkGraph = fromUtf8Bytes(rawJson.toByteArray(Charsets.UTF_8))

        /**
         * Zero-regex, zero-boxing ASCII scanner directly into primitive CSR arrays.
         * Parses a ~2 MB city walk graph (50k+ nodes, 65k+ edges) in ~15–30 ms on a watch CPU
         * without allocating MatchResult/String/boxed Double objects.
         */
        fun fromUtf8Bytes(bytes: ByteArray): WalkGraph {
            val nodesRange = findArrayBounds(bytes, NODES_KEY)
                ?: throw IllegalArgumentException("walk_graph.json missing 'nodes' array")
            val edgesRange = findArrayBounds(bytes, EDGES_KEY)
                ?: throw IllegalArgumentException("walk_graph.json missing 'edges' array")

            val scanner = ByteScanner(bytes)

            // Pass 1: Scan nodes directly into primitive DoubleArrays
            var cap = 2048
            var lats = DoubleArray(cap)
            var lons = DoubleArray(cap)
            var nodeCount = 0
            var expectingLat = true
            var pendingLat = 0.0

            scanner.pos = nodesRange.first + 1
            val nodesEnd = nodesRange.last
            while (scanner.pos < nodesEnd) {
                val b = bytes[scanner.pos].toInt()
                if ((b in '0'.code..'9'.code) || b == '-'.code || b == '+'.code) {
                    val value = scanner.parseDouble(nodesEnd)
                    if (expectingLat) {
                        pendingLat = value
                        expectingLat = false
                    } else {
                        if (!pendingLat.isFinite() || !value.isFinite() ||
                            pendingLat !in -90.0..90.0 || value !in -180.0..180.0
                        ) {
                            throw IllegalArgumentException(
                                "Invalid walk_graph coordinate at node $nodeCount: ($pendingLat, $value)"
                            )
                        }
                        if (nodeCount == cap) {
                            cap *= 2
                            lats = lats.copyOf(cap)
                            lons = lons.copyOf(cap)
                        }
                        lats[nodeCount] = pendingLat
                        lons[nodeCount] = value
                        nodeCount++
                        expectingLat = true
                    }
                } else {
                    scanner.pos++
                }
            }
            if (!expectingLat) {
                throw IllegalArgumentException("Truncated lat/lon pair in walk_graph 'nodes' array")
            }
            if (lats.size != nodeCount) {
                lats = lats.copyOf(nodeCount)
                lons = lons.copyOf(nodeCount)
            }

            // Pass 2: Scan edges directly into primitive IntArrays and compute vertex degrees
            val degree = IntArray(nodeCount)
            var edgeCap = max(2048, nodeCount)
            var edgeU = IntArray(edgeCap)
            var edgeV = IntArray(edgeCap)
            var edgeW = IntArray(edgeCap)
            var validEdges = 0
            var fieldIdx = 0
            var curU = 0
            var curV = 0

            scanner.pos = edgesRange.first + 1
            val edgesEnd = edgesRange.last
            while (scanner.pos < edgesEnd) {
                val b = bytes[scanner.pos].toInt()
                if ((b in '0'.code..'9'.code) || b == '-'.code || b == '+'.code) {
                    val value = scanner.parseInt(edgesEnd)
                    when (fieldIdx) {
                        0 -> {
                            curU = value
                            fieldIdx = 1
                        }
                        1 -> {
                            curV = value
                            fieldIdx = 2
                        }
                        else -> {
                            val w = value.coerceAtLeast(1)
                            if (curU in 0 until nodeCount && curV in 0 until nodeCount && curU != curV) {
                                if (validEdges == edgeCap) {
                                    edgeCap *= 2
                                    edgeU = edgeU.copyOf(edgeCap)
                                    edgeV = edgeV.copyOf(edgeCap)
                                    edgeW = edgeW.copyOf(edgeCap)
                                }
                                edgeU[validEdges] = curU
                                edgeV[validEdges] = curV
                                edgeW[validEdges] = w
                                degree[curU]++
                                degree[curV]++
                                validEdges++
                            }
                            fieldIdx = 0
                        }
                    }
                } else {
                    scanner.pos++
                }
            }

            // Pass 3: Build compact CSR adjacency arrays
            val offsets = IntArray(nodeCount + 1)
            for (nIdx in 0 until nodeCount) {
                offsets[nIdx + 1] = offsets[nIdx] + degree[nIdx]
            }

            val totalDirected = offsets[nodeCount]
            val neighbors = IntArray(totalDirected)
            val weights = IntArray(totalDirected)
            val cursor = offsets.copyOf(nodeCount)

            for (eIdx in 0 until validEdges) {
                val u = edgeU[eIdx]
                val v = edgeV[eIdx]
                val w = edgeW[eIdx]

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

        /** Local, zero-boxing ASCII number scanner replacing ThreadLocal<Int> (fixes P9). */
        private class ByteScanner(private val bytes: ByteArray) {
            var pos: Int = 0

            fun parseDouble(limit: Int): Double {
                var i = pos
                var neg = false
                if (i < limit && bytes[i] == '-'.code.toByte()) {
                    neg = true
                    i++
                } else if (i < limit && bytes[i] == '+'.code.toByte()) {
                    i++
                }

                var intPart = 0.0
                while (i < limit) {
                    val d = bytes[i].toInt() - '0'.code
                    if (d !in 0..9) break
                    intPart = intPart * 10.0 + d
                    i++
                }

                var fracPart = 0.0
                var fracScale = 1.0
                if (i < limit && bytes[i] == '.'.code.toByte()) {
                    i++
                    while (i < limit) {
                        val d = bytes[i].toInt() - '0'.code
                        if (d !in 0..9) break
                        fracPart = fracPart * 10.0 + d
                        fracScale *= 10.0
                        i++
                    }
                }

                var value = intPart + (fracPart / fracScale)
                if (i < limit && (bytes[i] == 'e'.code.toByte() || bytes[i] == 'E'.code.toByte())) {
                    i++
                    var expNeg = false
                    if (i < limit && bytes[i] == '-'.code.toByte()) {
                        expNeg = true
                        i++
                    } else if (i < limit && bytes[i] == '+'.code.toByte()) {
                        i++
                    }
                    var exp = 0
                    while (i < limit) {
                        val d = bytes[i].toInt() - '0'.code
                        if (d !in 0..9) break
                        if (exp < 1_000) {
                            exp = exp * 10 + d
                        }
                        i++
                    }
                    if (expNeg) exp = -exp
                    value *= 10.0.pow(exp)
                }

                pos = i
                return if (neg) -value else value
            }

            fun parseInt(limit: Int): Int {
                val start = pos
                var i = start
                var neg = false
                if (i < limit && bytes[i] == '-'.code.toByte()) {
                    neg = true
                    i++
                } else if (i < limit && bytes[i] == '+'.code.toByte()) {
                    i++
                }

                var acc = 0
                while (i < limit) {
                    val d = bytes[i].toInt() - '0'.code
                    if (d !in 0..9) break
                    acc = acc * 10 + d
                    i++
                }

                // Gracefully consume decimal/exponent tail if an edge weight is formatted as float
                if (i < limit && (bytes[i] == '.'.code.toByte() || bytes[i] == 'e'.code.toByte() || bytes[i] == 'E'.code.toByte())) {
                    pos = start
                    return parseDouble(limit).toInt()
                }

                pos = i
                return if (neg) -acc else acc
            }
        }

        private fun findArrayBounds(bytes: ByteArray, key: ByteArray): IntRange? {
            val keyIdx = indexOfBytes(bytes, key)
            if (keyIdx < 0) return null
            var openIdx = keyIdx + key.size
            while (openIdx < bytes.size && bytes[openIdx] != '['.code.toByte()) {
                openIdx++
            }
            if (openIdx >= bytes.size) return null

            var depth = 0
            for (i in openIdx until bytes.size) {
                when (bytes[i].toInt()) {
                    '['.code -> depth++
                    ']'.code -> {
                        depth--
                        if (depth == 0) return openIdx..i
                    }
                }
            }
            return null
        }

        private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
            val maxStart = haystack.size - needle.size
            if (maxStart < 0) return -1
            val first = needle[0]
            var i = 0
            while (i <= maxStart) {
                if (haystack[i] == first) {
                    var matched = true
                    for (j in 1 until needle.size) {
                        if (haystack[i + j] != needle[j]) {
                            matched = false
                            break
                        }
                    }
                    if (matched) return i
                }
                i++
            }
            return -1
        }
    }
}

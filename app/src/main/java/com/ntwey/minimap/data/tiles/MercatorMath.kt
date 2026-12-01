package com.ntwey.minimap.data.tiles

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure-Kotlin Web Mercator, Slippy Map, and Fog-of-War grid geometry helpers.
 * Matches the coordinate conventions used in `tools/build_mbtiles.py` and `tools/fetch_pois.py`.
 */
object MercatorMath {
    const val TILE_SIZE = 256
    const val MAX_MERCATOR_LAT = 85.05112878
    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val EARTH_CIRCUMFERENCE_M = 40_075_016.686

    /**
     * Global fog-of-war grid resolution: 2^22 cells across the Web Mercator world
     * (~9.5 m at equator, ~6.5 m at mid-latitudes like Zurich/Berlin).
     */
    const val FOG_GRID_BITS = 22
    const val FOG_GRID_SIZE = 1 shl FOG_GRID_BITS

    data class NormPoint(val nx: Double, val ny: Double)
    data class WorldPixel(val x: Double, val y: Double)
    data class TileCoord(val x: Int, val y: Int)
    data class GridCell(val gx: Int, val gy: Int) {
        fun pack(): Long = (gx.toLong() shl 32) or (gy.toLong() and 0xFFFF_FFFFL)
    }

    /** Project WGS84 (lat, lon) into normalized Web Mercator [0.0, 1.0]. */
    fun latLonToNorm(lat: Double, lon: Double): NormPoint {
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val nx = (lon + 180.0) / 360.0
        val latRad = Math.toRadians(clampedLat)
        val ny = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0
        return NormPoint(nx, ny)
    }

    /** Convert normalized Web Mercator [0.0, 1.0] back into WGS84 (lat, lon). */
    fun normToLatLon(nx: Double, ny: Double): Pair<Double, Double> {
        val lon = nx * 360.0 - 180.0
        val latRad = atan(sinh(PI * (1.0 - 2.0 * ny)))
        return Math.toDegrees(latRad) to lon
    }

    /** Convert WGS84 (lat, lon) into continuous world pixel coordinates at fractional zoom. */
    fun latLonToWorldPixel(lat: Double, lon: Double, zoom: Double): WorldPixel {
        val worldPx = TILE_SIZE * 2.0.pow(zoom)
        val norm = latLonToNorm(lat, lon)
        return WorldPixel(norm.nx * worldPx, norm.ny * worldPx)
    }

    /** Convert WGS84 (lat, lon) into integer XYZ tile coordinates at integer zoom. */
    fun latLonToTile(lat: Double, lon: Double, zoom: Int): TileCoord {
        val n = 1 shl zoom
        val norm = latLonToNorm(lat, lon)
        val x = floor(norm.nx * n).toInt().coerceIn(0, n - 1)
        val y = floor(norm.ny * n).toInt().coerceIn(0, n - 1)
        return TileCoord(x, y)
    }

    /** MBTiles stores rows in bottom-up TMS order instead of top-down XYZ order. */
    fun xyzToTms(zoom: Int, xyzY: Int): Int = (1 shl zoom) - 1 - xyzY

    /** Quantize WGS84 (lat, lon) into a persistent global fog-of-war grid cell. */
    fun latLonToFogCell(lat: Double, lon: Double): GridCell {
        val norm = latLonToNorm(lat, lon)
        val gx = floor(norm.nx * FOG_GRID_SIZE).toInt().coerceIn(0, FOG_GRID_SIZE - 1)
        val gy = floor(norm.ny * FOG_GRID_SIZE).toInt().coerceIn(0, FOG_GRID_SIZE - 1)
        return GridCell(gx, gy)
    }

    /** Center of a fog-of-war grid cell in continuous world pixels at fractional zoom. */
    fun fogCellToWorldPixel(gx: Int, gy: Int, zoom: Double): WorldPixel {
        val worldPx = TILE_SIZE * 2.0.pow(zoom)
        val nx = (gx + 0.5) / FOG_GRID_SIZE.toDouble()
        val ny = (gy + 0.5) / FOG_GRID_SIZE.toDouble()
        return WorldPixel(nx * worldPx, ny * worldPx)
    }

    /** Approximate ground meters per screen pixel at a given latitude and zoom. */
    fun metersPerPixel(lat: Double, zoom: Double): Double {
        val cosLat = cos(Math.toRadians(lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)))
            .coerceAtLeast(0.01)
        return (EARTH_CIRCUMFERENCE_M * cosLat) / (TILE_SIZE * 2.0.pow(zoom))
    }

    /** Great-circle distance in meters between two WGS84 points. */
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val a = sin(dPhi / 2.0).pow(2) + cos(phi1) * cos(phi2) * sin(dLambda / 2.0).pow(2)
        return 2.0 * EARTH_RADIUS_M * asin(min(1.0, sqrt(max(0.0, a))))
    }

    /** Initial compass bearing in degrees [0, 360) from point 1 to point 2 (0 = North). */
    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val deg = Math.toDegrees(atan2(y, x))
        return ((deg + 360.0) % 360.0).toFloat()
    }
}

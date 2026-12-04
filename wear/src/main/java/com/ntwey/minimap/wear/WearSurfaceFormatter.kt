package com.ntwey.minimap.wear

import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import java.util.Locale
import kotlin.math.roundToInt

data class WearSurfaceSnapshot(
    val discoveredCount: Int,
    val totalCount: Int,
    val nearestDistanceMeters: Double?,
    val nearestCardinal: String?,
) {
    val shortCountLabel: String get() = "? $discoveredCount/$totalCount"

    val completionPercent: Int
        get() = if (totalCount > 0) ((discoveredCount * 100f) / totalCount).roundToInt().coerceIn(0, 100) else 0

    val nearestSummary: String?
        get() {
            val d = nearestDistanceMeters ?: return null
            val meters = d.roundToInt()
            val dist = if (meters >= 1000) {
                String.format(Locale.US, "%.1f km", meters / 1000.0)
            } else {
                "$meters m"
            }
            return if (nearestCardinal != null) "$dist $nearestCardinal" else dist
        }
}

/**
 * Pure-Kotlin snapshot builder for Wear OS Watch-Face Complications and Tiles (F4).
 */
object WearSurfaceFormatter {

    fun buildSnapshot(
        pois: List<PoiEntity>,
        currentLat: Double?,
        currentLon: Double?,
    ): WearSurfaceSnapshot {
        val total = pois.size
        val discovered = pois.count { it.discovered }
        if (currentLat == null || currentLon == null) {
            return WearSurfaceSnapshot(
                discoveredCount = discovered,
                totalCount = total,
                nearestDistanceMeters = null,
                nearestCardinal = null,
            )
        }

        val nearest = pois
            .asSequence()
            .filter { !it.discovered }
            .map { poi -> poi to MercatorMath.haversineMeters(currentLat, currentLon, poi.lat, poi.lon) }
            .minByOrNull { it.second }

        val cardinal = nearest?.first?.let { poi ->
            bearingToCardinal(MercatorMath.bearingDegrees(currentLat, currentLon, poi.lat, poi.lon))
        }

        return WearSurfaceSnapshot(
            discoveredCount = discovered,
            totalCount = total,
            nearestDistanceMeters = nearest?.second,
            nearestCardinal = cardinal,
        )
    }

    fun bearingToCardinal(degrees: Float): String {
        val norm = ((degrees % 360f) + 360f) % 360f
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return dirs[((norm + 22.5f) / 45f).toInt() and 7]
    }
}

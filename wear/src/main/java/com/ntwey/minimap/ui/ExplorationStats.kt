package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.cos

data class CategoryProgress(
    val category: String,
    val discovered: Int,
    val total: Int,
)

data class ExplorationStats(
    val discoveredCount: Int = 0,
    val totalPoiCount: Int = 0,
    val landmarkCompletionFraction: Float = 0f,
    val fogClearedPercent: Float = 0f,
    val uniqueExploredKm: Double = 0.0,
    val categoryBreakdown: List<CategoryProgress> = emptyList(),
)

/**
 * Pure-Kotlin calculator for F7 Exploration Stats (landmark completion, city fog-cleared %,
 * unique explored distance, and category breakdown) and F1 Codex category glyphs.
 */
object ExplorationStatsCalculator {

    /** 2^3 = 8×8 fog cells (~52 m × 52 m macro-block, matching the ~80 m reveal footprint). */
    const val MACRO_BLOCK_SHIFT = 3

    private const val EARTH_CIRCUMFERENCE_M = 40_075_016.686

    data class FogCellBox(
        val minGx: Int,
        val maxGx: Int,
        val minGy: Int,
        val maxGy: Int,
    ) {
        val totalMacroBlocks: Long
            get() {
                val width = ((maxGx shr MACRO_BLOCK_SHIFT) - (minGx shr MACRO_BLOCK_SHIFT) + 1).coerceAtLeast(1)
                val height = ((maxGy shr MACRO_BLOCK_SHIFT) - (minGy shr MACRO_BLOCK_SHIFT) + 1).coerceAtLeast(1)
                return width.toLong() * height.toLong()
            }
    }

    fun boundsToFogCellBox(bounds: MBTilesReader.Bounds): FogCellBox {
        val nw = MercatorMath.latLonToFogCell(bounds.north, bounds.west)
        val se = MercatorMath.latLonToFogCell(bounds.south, bounds.east)
        return FogCellBox(
            minGx = minOf(nw.gx, se.gx),
            maxGx = maxOf(nw.gx, se.gx),
            minGy = minOf(nw.gy, se.gy),
            maxGy = maxOf(nw.gy, se.gy),
        )
    }

    /** Approximate width of one fog grid cell in meters at [latitude]. */
    fun fogCellMetersAtLat(latitude: Double): Double {
        val cosLat = cos(Math.toRadians(latitude.coerceIn(-MercatorMath.MAX_MERCATOR_LAT, MercatorMath.MAX_MERCATOR_LAT)))
            .coerceAtLeast(0.01)
        return (EARTH_CIRCUMFERENCE_M * cosLat) / MercatorMath.FOG_GRID_SIZE.toDouble()
    }

    fun compute(
        pois: List<PoiEntity>,
        bounds: MBTilesReader.Bounds?,
        visitedCellsInArea: Int,
        visitedMacroBlocksInArea: Int,
        referenceLat: Double,
    ): ExplorationStats {
        val totalPois = pois.size
        val discoveredPois = pois.count { it.discovered }
        val completion = if (totalPois > 0) {
            (discoveredPois.toFloat() / totalPois.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        val fogPercent = if (bounds != null && visitedMacroBlocksInArea > 0) {
            val totalBlocks = boundsToFogCellBox(bounds).totalMacroBlocks
            ((visitedMacroBlocksInArea.toDouble() / totalBlocks.toDouble()) * 100.0)
                .toFloat()
                .coerceIn(0f, 100f)
        } else {
            0f
        }

        val cellMeters = fogCellMetersAtLat(referenceLat)
        val exploredKm = (visitedCellsInArea.coerceAtLeast(0) * cellMeters) / 1000.0

        val breakdown = pois
            .groupBy { it.category.lowercase().ifBlank { "attraction" } }
            .map { (cat, list) ->
                CategoryProgress(
                    category = cat,
                    discovered = list.count { it.discovered },
                    total = list.size,
                )
            }
            .sortedWith(
                compareByDescending<CategoryProgress> { it.discovered }
                    .thenByDescending { it.total }
                    .thenBy { it.category }
            )

        return ExplorationStats(
            discoveredCount = discoveredPois,
            totalPoiCount = totalPois,
            landmarkCompletionFraction = completion,
            fogClearedPercent = fogPercent,
            uniqueExploredKm = exploredKm,
            categoryBreakdown = breakdown,
        )
    }

    fun categoryGlyph(category: String): String = when (category.lowercase()) {
        "castle", "fort", "ruins" -> "♜"
        "church", "cathedral", "chapel", "monastery" -> "⛪"
        "viewpoint", "tower" -> "◉"
        "museum", "gallery" -> "🏛"
        "monument", "memorial", "statue" -> "✦"
        "fountain", "artwork" -> "⛲"
        "park", "garden", "nature" -> "✿"
        "bridge" -> "⌒"
        else -> "★"
    }

    fun formatCategoryLabel(category: String): String {
        val clean = category.replace('_', ' ').trim()
        if (clean.isEmpty()) return "Landmark"
        return clean.replaceFirstChar { it.uppercase() }
    }
}

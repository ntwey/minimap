package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogConfig
import kotlin.math.cos

internal data class FogCellBounds(
    val minGx: Int,
    val maxGx: Int,
    val minGy: Int,
    val maxGy: Int,
)

/**
 * Pure-Kotlin viewport math & zoom-adaptive spatial clustering for visited fog-of-war cells.
 * Extracted from `MinimapViewModel` so fog querying & coarsening can be tested independently (P2).
 */
internal object FogViewportQuery {
    const val MAX_RENDERED_FOG_CELLS = 1500
    private const val VIEWPORT_HALF_RADIUS_PX = 360.0

    fun computeBounds(lat: Double, lon: Double, zoom: Float): FogCellBounds {
        val halfSpanMeters =
            MercatorMath.metersPerPixel(lat, zoom.toDouble()) * VIEWPORT_HALF_RADIUS_PX +
                FogConfig.REVEAL_RADIUS_METERS
        val dLat = halfSpanMeters / 111_320.0
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.1)
        val dLon = dLat / cosLat

        val nw = MercatorMath.latLonToFogCell(lat + dLat, lon - dLon)
        val se = MercatorMath.latLonToFogCell(lat - dLat, lon + dLon)
        return FogCellBounds(
            minGx = minOf(nw.gx, se.gx),
            maxGx = maxOf(nw.gx, se.gx),
            minGy = minOf(nw.gy, se.gy),
            maxGy = maxOf(nw.gy, se.gy),
        )
    }

    fun mergeWithSimAndCoarsen(
        dbCells: List<VisitedCellEntity>,
        simCells: List<VisitedCellEntity>?,
        bounds: FogCellBounds,
        zoom: Float,
    ): List<VisitedCellEntity> {
        val combined = if (simCells.isNullOrEmpty()) {
            dbCells
        } else {
            val merged = LinkedHashSet<VisitedCellEntity>(dbCells.size + simCells.size)
            merged.addAll(dbCells)
            for (cell in simCells) {
                if (cell.gx in bounds.minGx..bounds.maxGx && cell.gy in bounds.minGy..bounds.maxGy) {
                    merged.add(cell)
                }
            }
            merged.toList()
        }
        return coarsen(combined, zoom)
    }

    /**
     * At wide zoom levels (below Z15.5), adjacent 6.5 m fog cells overlap into the exact same
     * pixels. Bucketing them into 2x2 or 4x4 clusters keeps Canvas drawing fast and bounded.
     */
    fun coarsen(
        cells: List<VisitedCellEntity>,
        zoom: Float,
        maxCells: Int = MAX_RENDERED_FOG_CELLS,
    ): List<VisitedCellEntity> {
        val shift = when {
            zoom < 14.0f -> 2 // 4x4 cell clusters (~26 m)
            zoom < 15.5f -> 1 // 2x2 cell clusters (~13 m)
            else -> 0
        }
        if (shift == 0 && cells.size <= maxCells) return cells

        val halfBucket = if (shift > 0) 1 shl (shift - 1) else 0
        val seen = HashSet<Long>(minOf(cells.size, maxCells))
        val out = ArrayList<VisitedCellEntity>(minOf(cells.size, maxCells))
        for (cell in cells) {
            val bx = cell.gx shr shift
            val by = cell.gy shr shift
            val key = (bx.toLong() shl 32) or (by.toLong() and 0xFFFF_FFFFL)
            if (seen.add(key)) {
                out.add(
                    if (shift == 0) cell
                    else VisitedCellEntity((bx shl shift) + halfBucket, (by shl shift) + halfBucket)
                )
                if (out.size >= maxCells) break
            }
        }
        return out
    }
}

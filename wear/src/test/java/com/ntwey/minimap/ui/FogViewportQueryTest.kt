package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.VisitedCellEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FogViewportQueryTest {

    @Test
    fun coarsen_keepsAllCellsAtWalkingZoomWithinLimit() {
        val cells = listOf(
            VisitedCellEntity(100, 200),
            VisitedCellEntity(101, 200),
            VisitedCellEntity(100, 201),
            VisitedCellEntity(101, 201),
        )
        val result = FogViewportQuery.coarsen(cells, zoom = 18.0f)
        assertEquals(4, result.size)
    }

    @Test
    fun coarsen_bucketsAdjacentCellsAtWideZoom() {
        val cells = listOf(
            VisitedCellEntity(100, 200),
            VisitedCellEntity(101, 200),
            VisitedCellEntity(100, 201),
            VisitedCellEntity(101, 201),
        )
        // Below Z15.5 -> 2x2 cluster collapses all 4 cells into 1 centered cell
        val zoomedOut = FogViewportQuery.coarsen(cells, zoom = 15.0f)
        assertEquals(1, zoomedOut.size)

        // Below Z14.0 -> 4x4 cluster collapses even wider groups
        val wide = FogViewportQuery.coarsen(
            cells + VisitedCellEntity(102, 202) + VisitedCellEntity(103, 203),
            zoom = 13.0f,
        )
        assertEquals(1, wide.size)
    }

    @Test
    fun mergeWithSimAndCoarsen_filtersOutOfBoundsSimCellsAndDeduplicates() {
        val bounds = FogCellBounds(minGx = 10, maxGx = 20, minGy = 10, maxGy = 20)
        val db = listOf(VisitedCellEntity(12, 12))
        val sim = listOf(
            VisitedCellEntity(12, 12), // duplicate of db
            VisitedCellEntity(15, 15), // inside bounds
            VisitedCellEntity(99, 99), // outside bounds
        )
        val merged = FogViewportQuery.mergeWithSimAndCoarsen(db, sim, bounds, zoom = 18.0f)
        assertEquals(2, merged.size)
        assertTrue(VisitedCellEntity(12, 12) in merged)
        assertTrue(VisitedCellEntity(15, 15) in merged)
    }
}

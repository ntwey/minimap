package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MBTilesReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorationStatsTest {

    @Test
    fun emptyPoisAndNullBoundsProduceZeroStats() {
        val stats = ExplorationStatsCalculator.compute(
            pois = emptyList(),
            bounds = null,
            visitedCellsInArea = 0,
            visitedMacroBlocksInArea = 0,
            referenceLat = 46.9480,
        )

        assertEquals(0, stats.discoveredCount)
        assertEquals(0, stats.totalPoiCount)
        assertEquals(0f, stats.landmarkCompletionFraction, 0.0001f)
        assertEquals(0f, stats.fogClearedPercent, 0.0001f)
        assertEquals(0.0, stats.uniqueExploredKm, 0.0001)
        assertTrue(stats.categoryBreakdown.isEmpty())
    }

    @Test
    fun computesCompletionFractionFogPercentDistanceAndSortedCategoryBreakdown() {
        val bernBounds = MBTilesReader.Bounds(
            west = 7.424788,
            south = 46.922144,
            east = 7.493212,
            north = 46.968856,
        )
        val totalBlocks = ExplorationStatsCalculator.boundsToFogCellBox(bernBounds).totalMacroBlocks
        assertTrue("Expected positive macro-block count for Bern", totalBlocks > 100L)

        val pois = listOf(
            PoiEntity("1", "Zytglogge", "monument", 46.948, 7.447, "Clock tower", discovered = true, discoveredAt = 100L),
            PoiEntity("2", "Münster", "church", 46.947, 7.451, "Cathedral", discovered = true, discoveredAt = 200L),
            PoiEntity("3", "Rosengarten", "viewpoint", 46.952, 7.460, "Park overlook", discovered = false),
            PoiEntity("4", "Bundeshaus", "monument", 46.946, 7.444, "Parliament", discovered = false),
        )

        val stats = ExplorationStatsCalculator.compute(
            pois = pois,
            bounds = bernBounds,
            visitedCellsInArea = 200,
            visitedMacroBlocksInArea = (totalBlocks / 10L).toInt(),
            referenceLat = 46.9480,
        )

        assertEquals(2, stats.discoveredCount)
        assertEquals(4, stats.totalPoiCount)
        assertEquals(0.5f, stats.landmarkCompletionFraction, 0.001f)
        assertEquals(10.0f, stats.fogClearedPercent, 0.5f)
        // 200 cells * ~6.52 m/cell at Bern latitude ≈ 1.30 km
        assertEquals(1.30, stats.uniqueExploredKm, 0.15)

        // Categories sorted by discovered desc, then total desc, then name
        assertEquals(3, stats.categoryBreakdown.size)
        assertEquals("monument", stats.categoryBreakdown[0].category)
        assertEquals(1, stats.categoryBreakdown[0].discovered)
        assertEquals(2, stats.categoryBreakdown[0].total)
        assertEquals("church", stats.categoryBreakdown[1].category)
        assertEquals("viewpoint", stats.categoryBreakdown[2].category)
    }
}

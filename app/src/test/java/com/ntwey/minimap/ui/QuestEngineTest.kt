package com.ntwey.minimap.ui

import com.ntwey.minimap.data.DistanceFormatter
import com.ntwey.minimap.data.db.PoiEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestEngineTest {

    @Test
    fun buildsDailyMysteryAndMilestonesAndCategoryCollections() {
        val pois = listOf(
            PoiEntity("1", "Zytglogge", "monument", 46.948, 7.447, "", discovered = true, discoveredAt = 1L, citySlug = "bern"),
            PoiEntity("2", "Bundeshaus", "monument", 46.946, 7.444, "", discovered = false, citySlug = "bern"),
            PoiEntity("3", "Rosengarten", "viewpoint", 46.952, 7.460, "", discovered = false, citySlug = "bern"),
            PoiEntity("4", "Gurten", "viewpoint", 46.918, 7.443, "", discovered = false, citySlug = "bern"),
        )
        val stats = ExplorationStatsCalculator.compute(
            pois = pois,
            bounds = null,
            visitedCellsInArea = 160,
            visitedMacroBlocksInArea = 0,
            referenceLat = 46.948,
        )

        val daily = QuestEngine.buildDailyMystery(pois, epochDay = 20_000L)
        assertNotNull(daily)
        assertFalse(daily!!.completed)
        // Deterministic for same day
        assertEquals(daily.poiId, QuestEngine.buildDailyMystery(pois, epochDay = 20_000L)!!.poiId)

        val quests = QuestEngine.buildQuests(pois, stats)
        assertTrue(quests.any { it.id == "milestone_first" && it.completed })
        assertTrue(quests.any { it.id == "milestone_1km" && it.completed })
        assertTrue(quests.any { it.id == "cat_quest_monument" && it.current == 1 && it.target == 2 })
        assertTrue(quests.any { it.id == "cat_quest_viewpoint" && it.current == 0 && it.target == 2 })
    }

    @Test
    fun formatsDistancesInMetricAndImperial() {
        assertEquals("240 m", DistanceFormatter.formatMeters(240.0, useImperial = false))
        assertEquals("1.5 km", DistanceFormatter.formatMeters(1500.0, useImperial = false))
        assertEquals("328 ft", DistanceFormatter.formatMeters(100.0, useImperial = true))
        assertEquals("1.0 mi", DistanceFormatter.formatMeters(1609.344, useImperial = true))
    }
}

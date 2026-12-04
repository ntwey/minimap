package com.ntwey.minimap.wear

import com.ntwey.minimap.data.db.PoiEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearSurfaceFormatterTest {

    @Test
    fun buildsSnapshotWithNearestUndiscoveredDistanceAndCardinal() {
        val pois = listOf(
            PoiEntity("1", "Found One", "monument", 46.9480, 7.4474, "", discovered = true, discoveredAt = 1L),
            PoiEntity("2", "North Spot", "viewpoint", 46.9500, 7.4474, "", discovered = false),
            PoiEntity("3", "Far East", "castle", 46.9480, 7.4700, "", discovered = false),
        )

        val snap = WearSurfaceFormatter.buildSnapshot(pois, currentLat = 46.9480, currentLon = 7.4474)
        assertEquals("? 1/3", snap.shortCountLabel)
        assertEquals(33, snap.completionPercent)
        assertEquals("N", snap.nearestCardinal)
        assertTrue(snap.nearestSummary!!.endsWith("m N"))
    }

    @Test
    fun handlesMissingLocationFixCleanly() {
        val snap = WearSurfaceFormatter.buildSnapshot(emptyList(), currentLat = null, currentLon = null)
        assertEquals("? 0/0", snap.shortCountLabel)
        assertEquals(0, snap.completionPercent)
        assertNull(snap.nearestSummary)
    }
}

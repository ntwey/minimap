package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FogDiscoveryEngineTest {

    private class FakeFogStore(
        initialPois: List<PoiEntity> = emptyList(),
    ) : FogStore {
        val savedCells = mutableListOf<VisitedCellEntity>()
        val pois = initialPois.associateBy { it.id }.toMutableMap()

        override suspend fun loadAllVisitedCells(): List<VisitedCellEntity> = savedCells.toList()

        override suspend fun saveVisitedCells(cells: List<VisitedCellEntity>) {
            savedCells.addAll(cells)
        }

        override suspend fun getUndiscoveredPois(): List<PoiEntity> =
            pois.values.filter { !it.discovered }

        override suspend fun markPoiDiscovered(poiId: String, timestamp: Long) {
            pois[poiId]?.let { pois[poiId] = it.copy(discovered = true, discoveredAt = timestamp) }
        }
    }

    @Test
    fun deduplicatesRepeatedFixesInSameFogCell() = runTest {
        val store = FakeFogStore()
        val engine = FogDiscoveryEngine(store)

        val first = engine.onPositionUpdate(47.372900, 8.540800)
        val second = engine.onPositionUpdate(47.372902, 8.540802)

        assertEquals(1, first.newCells.size)
        assertTrue(second.newCells.isEmpty())
        assertEquals(1, store.savedCells.size)
    }

    @Test
    fun discoversPoiWithin35MetersAndDoesNotRetrigger() = runTest {
        val landmark = PoiEntity(
            id = "osm_node_1",
            name = "Lindenhof",
            category = "viewpoint",
            lat = 47.37290,
            lon = 8.54080,
            hint = "Hilltop viewpoint",
        )
        val store = FakeFogStore(listOf(landmark))
        val engine = FogDiscoveryEngine(
            store = store,
            discoveryRadiusMeters = 35.0,
            clockMs = { 123456789L },
        )

        // ~110 m away -> not discovered yet
        val farStep = engine.onPositionUpdate(47.37390, 8.54080)
        assertTrue(farStep.newlyDiscoveredPois.isEmpty())

        // ~11 m away -> discovered!
        val nearStep = engine.onPositionUpdate(47.37300, 8.54080)
        assertEquals(1, nearStep.newlyDiscoveredPois.size)
        assertEquals("osm_node_1", nearStep.newlyDiscoveredPois.first().id)
        assertEquals(123456789L, nearStep.newlyDiscoveredPois.first().discoveredAt)

        // Standing right on top afterwards -> should not trigger twice
        val repeatStep = engine.onPositionUpdate(47.37290, 8.54080)
        assertTrue(repeatStep.newlyDiscoveredPois.isEmpty())
    }
}

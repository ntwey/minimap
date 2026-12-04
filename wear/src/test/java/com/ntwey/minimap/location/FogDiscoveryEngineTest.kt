package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FogDiscoveryEngineTest {

    private class FakeFogStore(
        initialPois: List<PoiEntity> = emptyList(),
        initialCells: List<VisitedCellEntity> = emptyList(),
    ) : FogStore {
        val savedCells = LinkedHashSet<VisitedCellEntity>(initialCells)
        val pois = initialPois.associateBy { it.id }.toMutableMap()
        var boxQueryCount = 0

        override suspend fun loadVisitedCellsInBox(
            minGx: Int,
            maxGx: Int,
            minGy: Int,
            maxGy: Int,
        ): List<VisitedCellEntity> {
            boxQueryCount++
            return savedCells.filter { it.gx in minGx..maxGx && it.gy in minGy..maxGy }
        }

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

        val first = engine.onPositionUpdate(47.372900, 8.540800, timestampMs = 1_000L)
        val second = engine.onPositionUpdate(47.372902, 8.540802, timestampMs = 6_000L)

        assertEquals(1, first.newCells.size)
        assertTrue(second.newCells.isEmpty())
        assertEquals(1, store.savedCells.size)
        assertEquals(1, store.boxQueryCount)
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

    @Test
    fun fillsWalkingGapBetweenSparseFixes() = runTest {
        val store = FakeFogStore()
        val engine = FogDiscoveryEngine(store)

        // Walk ~78 m north over 60 s (~1.3 m/s, normal walking speed with background GPS)
        val t0 = 1_000_000L
        engine.onPositionUpdate(46.94800, 7.44740, timestampMs = t0)
        val step = engine.onPositionUpdate(46.94870, 7.44740, timestampMs = t0 + 60_000L)

        // ~78 m across ~6.5 m fog cells should yield ~10-14 intermediate cells, not just 1
        assertTrue("Expected continuous fog trail, got ${step.newCells.size}", step.newCells.size >= 8)
    }

    @Test
    fun skipsGapFillingAtVehicleSpeed() = runTest {
        val store = FakeFogStore()
        val engine = FogDiscoveryEngine(store)

        // Jump ~222 m north in 15 s (~14.8 m/s, tram/car speed)
        val t0 = 1_000_000L
        engine.onPositionUpdate(46.94800, 7.44740, timestampMs = t0)
        val step = engine.onPositionUpdate(46.95000, 7.44740, timestampMs = t0 + 15_000L)

        // Only the destination cell should be saved, no interpolated line
        assertEquals(1, step.newCells.size)
        assertEquals(2, store.savedCells.size)
    }

    @Test
    fun skipsGapFillingAfterResetTrack() = runTest {
        val store = FakeFogStore()
        val engine = FogDiscoveryEngine(store)

        val t0 = 1_000_000L
        engine.onPositionUpdate(46.94800, 7.44740, timestampMs = t0)
        engine.resetTrack()
        val step = engine.onPositionUpdate(46.94870, 7.44740, timestampMs = t0 + 60_000L)

        assertEquals(1, step.newCells.size)
    }

    @Test
    fun discoversPoiPassedBetweenTwoSparseFixes() = runTest {
        val zytglogge = PoiEntity(
            id = "osm_zytglogge",
            name = "Zytglogge",
            category = "monument",
            lat = 46.94800,
            lon = 7.44750, // ~8 m east of the walked north-south street
            hint = "Medieval clock tower",
        )
        val store = FakeFogStore(listOf(zytglogge))
        val engine = FogDiscoveryEngine(
            store = store,
            discoveryRadiusMeters = 35.0,
            clockMs = { 999L },
        )

        val t0 = 2_000_000L
        // Fix 1: ~60 m south of Zytglogge -> outside 35 m radius
        val s1 = engine.onPositionUpdate(46.94746, 7.44740, timestampMs = t0)
        assertTrue(s1.newlyDiscoveredPois.isEmpty())

        // Fix 2 (85 s later, ~1.4 m/s walking): ~60 m north of Zytglogge -> outside 35 m radius,
        // but the walked line passed ~8 m away from the tower!
        val s2 = engine.onPositionUpdate(46.94854, 7.44740, timestampMs = t0 + 85_000L)
        assertEquals(1, s2.newlyDiscoveredPois.size)
        assertEquals("osm_zytglogge", s2.newlyDiscoveredPois.first().id)
    }

    @Test
    fun doesNotDiscoverMidpointPoiAtVehicleSpeed() = runTest {
        val zytglogge = PoiEntity(
            id = "osm_zytglogge",
            name = "Zytglogge",
            category = "monument",
            lat = 46.94800,
            lon = 7.44750,
            hint = "Medieval clock tower",
        )
        val store = FakeFogStore(listOf(zytglogge))
        val engine = FogDiscoveryEngine(store = store, discoveryRadiusMeters = 35.0)

        val t0 = 2_000_000L
        engine.onPositionUpdate(46.94746, 7.44740, timestampMs = t0)
        // Same 120 m covered in 6 s (~20 m/s) -> vehicle, should NOT discover midpoint landmark
        val s2 = engine.onPositionUpdate(46.94854, 7.44740, timestampMs = t0 + 6_000L)
        assertTrue(s2.newlyDiscoveredPois.isEmpty())
    }

    @Test
    fun loadsOnlyLocalSpatialWindowAndSlidesCleanlyAcrossCities() = runTest {
        // Seed 5,000 distant cells in Zurich while walking in Bern -> cache must NOT load Zurich cells
        val zurichOrigin = MercatorMath.latLonToFogCell(47.3729, 8.5408)
        val distantCells = (0 until 5_000).map { i ->
            VisitedCellEntity(zurichOrigin.gx + (i % 100), zurichOrigin.gy + (i / 100))
        }
        val bernStart = MercatorMath.latLonToFogCell(46.9480, 7.4474)
        val store = FakeFogStore(initialCells = distantCells + VisitedCellEntity(bernStart.gx, bernStart.gy))
        val engine = FogDiscoveryEngine(store = store, cacheHalfWindowCells = 64)

        // Bern fix sees the already-visited Bern cell (0 new cells) and caches only the 1 local cell
        val bernStep = engine.onPositionUpdate(46.9480, 7.4474, timestampMs = 1_000L)
        assertTrue(bernStep.newCells.isEmpty())
        assertEquals(1, engine.cachedCellCountForTest())

        // Travelling to Zurich slides the spatial window and deduplicates against Zurich's saved cells
        val zurichStep = engine.onPositionUpdate(47.3729, 8.5408, timestampMs = 5_000_000L)
        assertTrue(zurichStep.newCells.isEmpty())
        assertTrue(engine.cachedCellCountForTest() <= 5_000)
        assertEquals(2, store.boxQueryCount)
    }
}

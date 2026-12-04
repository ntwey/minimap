package com.ntwey.minimap.ui

import com.ntwey.minimap.data.CityPackLoader
import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.routing.WalkGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MinimapViewModelConcurrencyTest {

    private class FakeMinimapDao(initialPois: List<PoiEntity> = emptyList()) : MinimapDao {
        private val cells = LinkedHashSet<VisitedCellEntity>()
        private val cellsFlow = MutableStateFlow<List<VisitedCellEntity>>(emptyList())
        private val poisFlow = MutableStateFlow(initialPois)

        override suspend fun insertVisitedCells(newCells: List<VisitedCellEntity>) {
            cells.addAll(newCells)
            cellsFlow.value = cells.toList()
        }

        override suspend fun getVisitedCellsInBox(
            minGx: Int,
            maxGx: Int,
            minGy: Int,
            maxGy: Int,
        ): List<VisitedCellEntity> = cells.filter { it.gx in minGx..maxGx && it.gy in minGy..maxGy }

        override suspend fun countVisitedCellsInBox(
            minGx: Int,
            maxGx: Int,
            minGy: Int,
            maxGy: Int,
        ): Int = cells.count { it.gx in minGx..maxGx && it.gy in minGy..maxGy }

        override suspend fun countVisitedMacroBlocksInBox(
            minGx: Int,
            maxGx: Int,
            minGy: Int,
            maxGy: Int,
        ): Int {
            val shift = ExplorationStatsCalculator.MACRO_BLOCK_SHIFT
            return cells
                .asSequence()
                .filter { it.gx in minGx..maxGx && it.gy in minGy..maxGy }
                .map { ((it.gx shr shift).toLong() shl 32) or ((it.gy shr shift).toLong() and 0xFFFF_FFFFL) }
                .distinct()
                .count()
        }

        override suspend fun getAllVisitedCells(): List<VisitedCellEntity> = cells.toList()

        override fun observeVisitedCellCount(): Flow<Int> = cellsFlow.map { it.size }
        override fun observeVisitedCellMaxRowId(): Flow<Long?> = cellsFlow.map { list ->
            if (list.isEmpty()) null else list.size.toLong()
        }

        override suspend fun clearVisitedCells() {
            cells.clear()
            cellsFlow.value = emptyList()
        }

        override suspend fun insertPoisIfMissing(pois: List<PoiEntity>) {
            val map = poisFlow.value.associateBy { it.id }.toMutableMap()
            for (poi in pois) {
                map.putIfAbsent(poi.id, poi)
            }
            poisFlow.value = map.values.toList()
        }

        override suspend fun updatePoiMetadata(
            id: String,
            name: String,
            category: String,
            lat: Double,
            lon: Double,
            hint: String,
            citySlug: String,
        ) {
            poisFlow.value = poisFlow.value.map { poi ->
                if (poi.id == id) poi.copy(
                    name = name,
                    category = category,
                    lat = lat,
                    lon = lon,
                    hint = hint,
                    citySlug = citySlug,
                ) else poi
            }
        }

        override suspend fun deleteDemoPois() {
            poisFlow.value = poisFlow.value.filterNot { it.id.startsWith("demo_") }
        }

        override fun observeAllPois(): Flow<List<PoiEntity>> = poisFlow

        override suspend fun getUndiscoveredPois(): List<PoiEntity> =
            poisFlow.value.filter { !it.discovered }

        override suspend fun getPoiCount(): Int = poisFlow.value.size

        override suspend fun markPoiDiscovered(poiId: String, timestamp: Long) {
            poisFlow.value = poisFlow.value.map { poi ->
                if (poi.id == poiId) poi.copy(discovered = true, discoveredAt = timestamp) else poi
            }
        }

        override suspend fun resetPoiDiscoveries() {
            poisFlow.value = poisFlow.value.map { it.copy(discovered = false, discoveredAt = null) }
        }
    }

    private class FakePackDataSource(
        var signature: String = "bern:1",
        private val dao: FakeMinimapDao,
        private val poisToImport: List<PoiEntity>,
        private val graphGate: CompletableDeferred<WalkGraph?>? = null,
    ) : CityPackDataSource {
        var openCalls = 0

        override fun computePackSignature(): String = signature
        override fun countMbtilesFiles(): Int = 1

        override suspend fun openTilePack(
            preferredLat: Double?,
            preferredLon: Double?,
            preferredCitySlug: String?,
        ): CityPackLoader.OpenedTilePack {
            openCalls++
            return CityPackLoader.OpenedTilePack(
                mapsDir = File("fake_maps"),
                activeCitySlug = "bern",
                activeBounds = null,
                reader = null,
                walkGraphFile = File("bern_walk_graph.json"),
                poiFiles = emptyList(),
                initialLat = 46.9480,
                initialLon = 7.4474,
                initialZoom = 16f,
            )
        }

        override suspend fun importPois(pack: CityPackLoader.OpenedTilePack): Int {
            dao.upsertPoisPreservingDiscovery(poisToImport)
            return poisToImport.size
        }

        override suspend fun loadWalkGraph(walkGraphFile: File?): WalkGraph? {
            if (graphGate != null) return graphGate.await()
            return WalkGraph.fromJson(
                """{"nodes":[[46.9480,7.4474],[46.9485,7.4480],[46.9490,7.4490]],"edges":[[0,1,70],[1,2,95]]}"""
            )
        }
    }

    private val samplePois = listOf(
        PoiEntity(
            id = "zytglogge",
            name = "Zytglogge",
            category = "monument",
            lat = 46.9485,
            lon = 7.4480,
            hint = "Medieval clock tower",
            citySlug = "bern",
        ),
        PoiEntity(
            id = "muenster",
            name = "Berner Münster",
            category = "church",
            lat = 46.9490,
            lon = 7.4490,
            hint = "Gothic cathedral",
            citySlug = "bern",
        ),
    )

    @Test
    fun loadsPoisImmediatelyBeforeSlowWalkGraphCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = FakeMinimapDao()
        val graphGate = CompletableDeferred<WalkGraph?>()
        val packSource = FakePackDataSource(dao = dao, poisToImport = samplePois, graphGate = graphGate)

        val controller = MinimapController(
            scope = controllerScope,
            dao = dao,
            packSource = packSource,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
        )

        // Advance until WalkGraph hits graphGate; POIs must already be published!
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, controller.uiState.value.totalPoiCount)
        assertFalse(controller.uiState.value.hasWalkGraph)

        // Pin target while graph is still loading (falls back to direct line first, then upgrades)
        controller.toggleInterestedPoi("muenster")
        advanceUntilIdle()
        assertNotNull(controller.uiState.value.activeRoute)
        assertFalse(controller.uiState.value.activeRoute!!.isStreetRouted)

        // Now complete walk graph load -> automatically upgrades active route to street route
        graphGate.complete(
            WalkGraph.fromJson(
                """{"nodes":[[46.9480,7.4474],[46.9485,7.4480],[46.9490,7.4490]],"edges":[[0,1,70],[1,2,95]]}"""
            )
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.hasWalkGraph)
        assertTrue(controller.uiState.value.activeRoute!!.isStreetRouted)

        controller.close()
        controllerScope.cancel()
    }

    @Test
    fun rapidReloadAndSimResetRemainConsistentWithoutStaleOverwrites() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = FakeMinimapDao()
        val packSource = FakePackDataSource(dao = dao, poisToImport = samplePois)

        val controller = MinimapController(
            scope = controllerScope,
            dao = dao,
            packSource = packSource,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
        )
        advanceUntilIdle()
        assertEquals(1, packSource.openCalls)

        // Duplicate reload calls with unchanged signature do not re-open pack
        controller.reloadCityPackIfChanged()
        controller.reloadCityPackIfChanged()
        advanceUntilIdle()
        assertEquals(1, packSource.openCalls)

        // Signature change triggers exactly one clean reload even when spammed
        packSource.signature = "bern:2"
        controller.reloadCityPackIfChanged()
        controller.reloadCityPackIfChanged()
        advanceUntilIdle()
        assertEquals(2, packSource.openCalls)

        // Start SIM walk, take a couple steps, then immediately resetProgress while SIM is active
        controller.toggleInterestedPoi("zytglogge")
        controller.toggleSimWalk()
        advanceTimeBy(1_500L)
        assertTrue(controller.uiState.value.isSimWalking)

        controller.resetProgress()
        advanceUntilIdle()

        assertFalse(controller.uiState.value.isSimWalking)
        assertNull(controller.uiState.value.interestedPoiId)
        assertNull(controller.uiState.value.activeRoute)
        assertEquals(0, controller.uiState.value.discoveredCount)

        controller.close()
        controllerScope.cancel()
    }

    @Test
    fun guideToPoiRoutesBackToDiscoveredCodexLandmark() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = FakeMinimapDao()
        val discoveredPois = listOf(
            samplePois[0].copy(discovered = true, discoveredAt = 1_700_000_000_000L),
            samplePois[1],
        )
        val packSource = FakePackDataSource(dao = dao, poisToImport = discoveredPois)

        val controller = MinimapController(
            scope = controllerScope,
            dao = dao,
            packSource = packSource,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
        )
        advanceUntilIdle()

        assertEquals(1, controller.uiState.value.explorationStats.discoveredCount)
        assertEquals(2, controller.uiState.value.explorationStats.totalPoiCount)
        assertEquals(0.5f, controller.uiState.value.explorationStats.landmarkCompletionFraction, 0.001f)

        // Codex "Guide me back" pins an already-discovered landmark and computes a street route
        controller.guideToPoi("zytglogge")
        advanceUntilIdle()

        assertEquals("zytglogge", controller.uiState.value.interestedPoiId)
        assertTrue(controller.uiState.value.allowDiscoveredTarget)
        assertNotNull(controller.uiState.value.activeRoute)
        assertTrue(controller.uiState.value.activeRoute!!.isStreetRouted)

        controller.close()
        controllerScope.cancel()
    }

    @Test
    fun mapPreferencesPersistAcrossControllerRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dao = FakeMinimapDao()
        val packSource = FakePackDataSource(dao = dao, poisToImport = samplePois)
        val inMemoryStore = object : com.ntwey.minimap.data.SettingsStore {
            var current = com.ntwey.minimap.data.AppSettings()
            override fun load() = current
            override fun save(settings: com.ntwey.minimap.data.AppSettings) {
                current = settings
            }
        }

        val scope1 = CoroutineScope(SupervisorJob() + dispatcher)
        val c1 = MinimapController(
            scope = scope1,
            dao = dao,
            packSource = packSource,
            settingsStore = inMemoryStore,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
        )
        advanceUntilIdle()
        c1.toggleHeadingUp()
        c1.adjustZoom(-1.0f)
        c1.toggleInterestedPoi("zytglogge")
        advanceUntilIdle()
        val savedZoom = c1.uiState.value.zoom
        c1.close()
        scope1.cancel()

        // Recreate controller after simulated process death -> state restores from SettingsStore
        val scope2 = CoroutineScope(SupervisorJob() + dispatcher)
        val c2 = MinimapController(
            scope = scope2,
            dao = dao,
            packSource = packSource,
            settingsStore = inMemoryStore,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
        )
        advanceUntilIdle()

        assertTrue(c2.uiState.value.headingUp)
        assertEquals(savedZoom, c2.uiState.value.zoom, 0.001f)
        assertEquals("zytglogge", c2.uiState.value.interestedPoiId)

        c2.close()
        scope2.cancel()
    }
}

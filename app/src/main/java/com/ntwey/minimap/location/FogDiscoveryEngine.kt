package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Storage abstraction so [FogDiscoveryEngine] can be unit-tested cleanly without Android/Room.
 */
interface FogStore {
    suspend fun loadAllVisitedCells(): List<VisitedCellEntity>
    suspend fun saveVisitedCells(cells: List<VisitedCellEntity>)
    suspend fun getUndiscoveredPois(): List<PoiEntity>
    suspend fun markPoiDiscovered(poiId: String, timestamp: Long)
}

class RoomFogStore(private val dao: MinimapDao) : FogStore {
    override suspend fun loadAllVisitedCells(): List<VisitedCellEntity> = dao.getAllVisitedCells()
    override suspend fun saveVisitedCells(cells: List<VisitedCellEntity>) = dao.insertVisitedCells(cells)
    override suspend fun getUndiscoveredPois(): List<PoiEntity> = dao.getUndiscoveredPois()
    override suspend fun markPoiDiscovered(poiId: String, timestamp: Long) =
        dao.markPoiDiscovered(poiId, timestamp)
}

data class FogStepResult(
    val newCells: List<VisitedCellEntity>,
    val newlyDiscoveredPois: List<PoiEntity>,
)

/**
 * Core fog-of-war & Witcher '?' discovery logic.
 * - Deduplicates visited grid cells in memory to minimize flash/SQLite writes.
 * - Uncovers any undiscovered '?' POI once the player walks within [discoveryRadiusMeters].
 */
class FogDiscoveryEngine(
    private val store: FogStore,
    private val discoveryRadiusMeters: Double = DEFAULT_DISCOVERY_RADIUS_M,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val visitedPacked = HashSet<Long>()
    private var hydrated = false

    suspend fun hydrateIfNeeded() {
        mutex.withLock {
            if (hydrated) return
            for (cell in store.loadAllVisitedCells()) {
                visitedPacked.add(MercatorMath.GridCell(cell.gx, cell.gy).pack())
            }
            hydrated = true
        }
    }

    suspend fun onPositionUpdate(lat: Double, lon: Double): FogStepResult {
        hydrateIfNeeded()

        return mutex.withLock {
            val cell = MercatorMath.latLonToFogCell(lat, lon)
            val packed = cell.pack()
            val newCells = if (visitedPacked.add(packed)) {
                val entity = VisitedCellEntity(cell.gx, cell.gy)
                store.saveVisitedCells(listOf(entity))
                listOf(entity)
            } else {
                emptyList()
            }

            val now = clockMs()
            val newlyDiscovered = mutableListOf<PoiEntity>()
            for (poi in store.getUndiscoveredPois()) {
                val dist = MercatorMath.haversineMeters(lat, lon, poi.lat, poi.lon)
                if (dist <= discoveryRadiusMeters) {
                    store.markPoiDiscovered(poi.id, now)
                    newlyDiscovered.add(poi.copy(discovered = true, discoveredAt = now))
                }
            }

            FogStepResult(
                newCells = newCells,
                newlyDiscoveredPois = newlyDiscovered,
            )
        }
    }

    companion object {
        const val DEFAULT_DISCOVERY_RADIUS_M = 35.0
    }
}

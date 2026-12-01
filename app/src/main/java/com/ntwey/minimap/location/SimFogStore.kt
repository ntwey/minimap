package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import java.util.concurrent.ConcurrentHashMap

/**
 * Throw-away [FogStore] used by SIM walk: reads real POIs / visited cells from Room but keeps all
 * simulated fog clearing and '?' discoveries in memory only, so indoor testing never pollutes your
 * real exploration progress. Everything is forgotten when SIM is stopped.
 */
class SimFogStore(private val dao: MinimapDao) : FogStore {

    private val simCells = ConcurrentHashMap.newKeySet<VisitedCellEntity>()
    private val simDiscovered = ConcurrentHashMap<String, Long>()

    val cells: Set<VisitedCellEntity> get() = simCells
    val discoveredPoiIds: Map<String, Long> get() = simDiscovered

    override suspend fun loadAllVisitedCells(): List<VisitedCellEntity> = dao.getAllVisitedCells()

    override suspend fun saveVisitedCells(cells: List<VisitedCellEntity>) {
        simCells.addAll(cells)
    }

    override suspend fun getUndiscoveredPois(): List<PoiEntity> =
        dao.getUndiscoveredPois().filter { !simDiscovered.containsKey(it.id) }

    override suspend fun markPoiDiscovered(poiId: String, timestamp: Long) {
        simDiscovered[poiId] = timestamp
    }
}

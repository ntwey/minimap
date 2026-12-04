package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import java.util.concurrent.ConcurrentHashMap

/**
 * Throw-away [FogStore] used by SIM walk: reads real POIs / visited cells in the local bounding box
 * from Room without loading the entire world table into RAM, and keeps simulated fog clearing and
 * '?' discoveries in bounded memory only. Everything is forgotten when SIM is stopped.
 */
class SimFogStore(private val dao: MinimapDao) : FogStore {

    private val simCells = ConcurrentHashMap.newKeySet<VisitedCellEntity>()
    private val simDiscovered = ConcurrentHashMap<String, Long>()

    val cells: Set<VisitedCellEntity> get() = simCells
    val discoveredPoiIds: Map<String, Long> get() = simDiscovered

    override suspend fun loadVisitedCellsInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): List<VisitedCellEntity> {
        val dbCells = dao.getVisitedCellsInBox(minGx, maxGx, minGy, maxGy)
        if (simCells.isEmpty()) return dbCells
        val merged = LinkedHashSet<VisitedCellEntity>(dbCells.size + minOf(simCells.size, 512))
        merged.addAll(dbCells)
        for (cell in simCells) {
            if (cell.gx in minGx..maxGx && cell.gy in minGy..maxGy) {
                merged.add(cell)
            }
        }
        return merged.toList()
    }

    override suspend fun saveVisitedCells(cells: List<VisitedCellEntity>) {
        if (simCells.size >= MAX_SIM_CELLS) {
            simCells.clear()
        }
        simCells.addAll(cells)
    }

    override suspend fun getUndiscoveredPois(): List<PoiEntity> =
        dao.getUndiscoveredPois().filter { !simDiscovered.containsKey(it.id) }

    override suspend fun markPoiDiscovered(poiId: String, timestamp: Long) {
        simDiscovered[poiId] = timestamp
    }

    companion object {
        private const val MAX_SIM_CELLS = 16_384
    }
}

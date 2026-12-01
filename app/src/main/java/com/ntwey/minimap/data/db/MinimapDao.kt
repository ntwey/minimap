package com.ntwey.minimap.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MinimapDao {

    // --- Fog of War ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVisitedCells(cells: List<VisitedCellEntity>)

    @Query(
        """
        SELECT * FROM visited_cells
        WHERE gx BETWEEN :minGx AND :maxGx
          AND gy BETWEEN :minGy AND :maxGy
        """
    )
    suspend fun getVisitedCellsInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): List<VisitedCellEntity>

    @Query("SELECT * FROM visited_cells")
    suspend fun getAllVisitedCells(): List<VisitedCellEntity>

    @Query("SELECT COUNT(*) FROM visited_cells")
    fun observeVisitedCellCount(): Flow<Int>

    // --- Sightseeing '?' POIs ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPoisIfMissing(pois: List<PoiEntity>)

    @Query("SELECT * FROM pois")
    fun observeAllPois(): Flow<List<PoiEntity>>

    @Query("SELECT * FROM pois WHERE discovered = 0")
    suspend fun getUndiscoveredPois(): List<PoiEntity>

    @Query("SELECT COUNT(*) FROM pois")
    suspend fun getPoiCount(): Int

    @Query("UPDATE pois SET discovered = 1, discoveredAt = :timestamp WHERE id = :poiId")
    suspend fun markPoiDiscovered(poiId: String, timestamp: Long)
}

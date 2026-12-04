package com.ntwey.minimap.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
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

    @Query(
        """
        SELECT COUNT(*) FROM visited_cells
        WHERE gx BETWEEN :minGx AND :maxGx
          AND gy BETWEEN :minGy AND :maxGy
        """
    )
    suspend fun countVisitedCellsInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): Int

    @Query(
        """
        SELECT COUNT(DISTINCT ((gx >> 3) << 32) | (gy >> 3)) FROM visited_cells
        WHERE gx BETWEEN :minGx AND :maxGx
          AND gy BETWEEN :minGy AND :maxGy
        """
    )
    suspend fun countVisitedMacroBlocksInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): Int

    @Query("SELECT * FROM visited_cells")
    suspend fun getAllVisitedCells(): List<VisitedCellEntity>

    @Query("SELECT COUNT(*) FROM visited_cells")
    fun observeVisitedCellCount(): Flow<Int>

    @Query("SELECT MAX(rowid) FROM visited_cells")
    fun observeVisitedCellMaxRowId(): Flow<Long?>

    @Query("DELETE FROM visited_cells")
    suspend fun clearVisitedCells()

    // --- Sightseeing '?' POIs ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPoisIfMissing(pois: List<PoiEntity>)

    @Query(
        """
        UPDATE pois
        SET name = :name,
            category = :category,
            lat = :lat,
            lon = :lon,
            hint = :hint,
            citySlug = :citySlug
        WHERE id = :id
        """
    )
    suspend fun updatePoiMetadata(
        id: String,
        name: String,
        category: String,
        lat: Double,
        lon: Double,
        hint: String,
        citySlug: String,
    )

    @Transaction
    suspend fun upsertPoisPreservingDiscovery(pois: List<PoiEntity>) {
        insertPoisIfMissing(pois)
        for (poi in pois) {
            updatePoiMetadata(
                id = poi.id,
                name = poi.name,
                category = poi.category,
                lat = poi.lat,
                lon = poi.lon,
                hint = poi.hint,
                citySlug = poi.citySlug,
            )
        }
    }

    @Query("DELETE FROM pois WHERE id LIKE 'demo_%'")
    suspend fun deleteDemoPois()

    @Query("SELECT * FROM pois")
    fun observeAllPois(): Flow<List<PoiEntity>>

    @Query("SELECT * FROM pois WHERE discovered = 0")
    suspend fun getUndiscoveredPois(): List<PoiEntity>

    @Query("SELECT COUNT(*) FROM pois")
    suspend fun getPoiCount(): Int

    @Query("UPDATE pois SET discovered = 1, discoveredAt = :timestamp WHERE id = :poiId")
    suspend fun markPoiDiscovered(poiId: String, timestamp: Long)

    @Query("UPDATE pois SET discovered = 0, discoveredAt = NULL")
    suspend fun resetPoiDiscoveries()

    @Transaction
    suspend fun resetProgress() {
        clearVisitedCells()
        resetPoiDiscoveries()
    }
}

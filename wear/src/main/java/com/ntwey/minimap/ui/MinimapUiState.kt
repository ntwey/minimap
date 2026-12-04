package com.ntwey.minimap.ui

import com.ntwey.minimap.data.AppSettings
import com.ntwey.minimap.data.CityPackLoader
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.routing.WalkGraph
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.health.WalkWorkoutMetrics
import com.ntwey.minimap.location.TrackingMode
import com.ntwey.minimap.location.TurnCue
import java.io.File

data class MinimapUiState(
    val lat: Double = CityPackLoader.DEFAULT_LAT,
    val lon: Double = CityPackLoader.DEFAULT_LON,
    val zoom: Float = DEFAULT_WALKING_ZOOM,
    val minZoom: Float = 12.5f,
    val maxZoom: Float = 19.5f,
    val azimuthDegrees: Float = 0f,
    val compassNeedsCalibration: Boolean = false,
    val headingUp: Boolean = false,
    val hasGpsFix: Boolean = false,
    val trackingMode: TrackingMode = TrackingMode.OFF,
    val hasOfflineTiles: Boolean = false,
    val hasWalkGraph: Boolean = false,
    val cityName: String = "Demo Area",
    val isSimWalking: Boolean = false,
    val visibleFogCells: List<VisitedCellEntity> = emptyList(),
    val pois: List<PoiEntity> = emptyList(),
    val interestedPoiId: String? = null,
    val allowDiscoveredTarget: Boolean = false,
    val activeRoute: WalkRoute? = null,
    val nextStepBearingDegrees: Float? = null,
    val upcomingTurn: TurnCue? = null,
    val sonarIntensity: Float = 0f,
    val activeDiscovery: PoiEntity? = null,
    val explorationStats: ExplorationStats = ExplorationStats(),
    val settings: AppSettings = AppSettings(),
    val availableCities: List<String> = emptyList(),
    val quests: List<ExplorationQuest> = emptyList(),
    val dailyMystery: DailyMysteryQuest? = null,
    val workoutMetrics: WalkWorkoutMetrics = WalkWorkoutMetrics(),
) {
    val discoveredCount: Int get() = pois.count { it.discovered }
    val totalPoiCount: Int get() = pois.size

    val interestedPoi: PoiEntity?
        get() = interestedPoiId?.let { id ->
            pois.firstOrNull { it.id == id && (allowDiscoveredTarget || !it.discovered) }
        }

    val nearestUndiscovered: Pair<PoiEntity, Double>?
        get() = pois
            .asSequence()
            .filter { !it.discovered }
            .map { poi -> poi to MercatorMath.haversineMeters(lat, lon, poi.lat, poi.lon) }
            .minByOrNull { it.second }

    companion object {
        const val DEFAULT_WALKING_ZOOM = 18.2f
    }
}

internal interface CityPackDataSource {
    fun computePackSignature(): String
    fun countMbtilesFiles(): Int
    fun listAvailableCitySlugs(): List<String> = emptyList()
    suspend fun openTilePack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
        preferredCitySlug: String? = null,
    ): CityPackLoader.OpenedTilePack
    suspend fun importPois(pack: CityPackLoader.OpenedTilePack): Int
    suspend fun loadWalkGraph(walkGraphFile: File?): WalkGraph?
}

internal class AndroidCityPackDataSource(
    private val cityPackLoader: CityPackLoader,
) : CityPackDataSource {
    override fun computePackSignature(): String {
        val files = cityPackLoader.mapsDirectory().listFiles()?.sortedBy { it.name }.orEmpty()
        return files.joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
    }

    override fun countMbtilesFiles(): Int {
        return cityPackLoader.mapsDirectory().listFiles { f ->
            f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
        }?.size ?: 0
    }

    override fun listAvailableCitySlugs(): List<String> = cityPackLoader.listAvailableCitySlugs()

    override suspend fun openTilePack(
        preferredLat: Double?,
        preferredLon: Double?,
        preferredCitySlug: String?,
    ): CityPackLoader.OpenedTilePack =
        cityPackLoader.openTilePack(preferredLat, preferredLon, preferredCitySlug)

    override suspend fun importPois(pack: CityPackLoader.OpenedTilePack): Int =
        cityPackLoader.importPois(pack)

    override suspend fun loadWalkGraph(walkGraphFile: File?): WalkGraph? =
        cityPackLoader.loadWalkGraph(walkGraphFile)
}

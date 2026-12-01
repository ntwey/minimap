package com.ntwey.minimap.ui

import android.app.Application
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ntwey.minimap.data.CityPackLoader
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogDiscoveryEngine
import com.ntwey.minimap.location.RoomFogStore
import com.ntwey.minimap.location.TrackingStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

data class MinimapUiState(
    val lat: Double = CityPackLoader.DEFAULT_LAT,
    val lon: Double = CityPackLoader.DEFAULT_LON,
    val zoom: Float = DEFAULT_WALKING_ZOOM,
    val minZoom: Float = 12.5f,
    val maxZoom: Float = 19.5f,
    val azimuthDegrees: Float = 0f,
    val headingUp: Boolean = false,
    val hasGpsFix: Boolean = false,
    val hasOfflineTiles: Boolean = false,
    val cityName: String = "Demo Area",
    val isSimWalking: Boolean = false,
    val visibleFogCells: List<VisitedCellEntity> = emptyList(),
    val pois: List<PoiEntity> = emptyList(),
    val activeDiscovery: PoiEntity? = null,
) {
    val discoveredCount: Int get() = pois.count { it.discovered }
    val totalPoiCount: Int get() = pois.size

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

class MinimapViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getInstance(application)
    private val dao = db.minimapDao()
    private val cityPackLoader = CityPackLoader(application, dao)
    private val simFogEngine = FogDiscoveryEngine(RoomFogStore(dao))

    private val _uiState = MutableStateFlow(MinimapUiState())
    val uiState: StateFlow<MinimapUiState> = _uiState.asStateFlow()

    @Volatile
    var tileReader: MBTilesReader? = null
        private set

    private var simWalkJob: Job? = null
    private var bannerDismissJob: Job? = null

    init {
        loadCityPack()
        observeDatabaseAndTracking()
    }

    private fun loadCityPack() {
        viewModelScope.launch {
            val pack = cityPackLoader.loadCityPack()
            tileReader?.close()
            tileReader = pack.reader

            val readerMin = (pack.reader?.metadata?.minZoom ?: 13).toFloat()
            val readerMax = (pack.reader?.metadata?.maxZoom ?: 17).toFloat()
            val minZ = minOf(readerMin, 12.5f)
            val maxZ = maxOf(readerMax + 2.5f, 19.5f)
            val startZoom = MinimapUiState.DEFAULT_WALKING_ZOOM.coerceIn(minZ, maxZ)

            _uiState.update { state ->
                state.copy(
                    lat = if (state.hasGpsFix) state.lat else pack.initialLat,
                    lon = if (state.hasGpsFix) state.lon else pack.initialLon,
                    zoom = startZoom,
                    minZoom = minZ,
                    maxZoom = maxZ,
                    hasOfflineTiles = pack.reader != null,
                    cityName = pack.reader?.metadata?.name ?: "Demo Area",
                )
            }
            refreshVisibleFogCells()
        }
    }

    private fun observeDatabaseAndTracking() {
        viewModelScope.launch {
            dao.observeAllPois().collect { pois ->
                _uiState.update { it.copy(pois = pois) }
            }
        }

        viewModelScope.launch {
            dao.observeVisitedCellCount().collect {
                refreshVisibleFogCells()
            }
        }

        viewModelScope.launch {
            TrackingStateBus.latestFix.collect { fix ->
                if (fix != null && !_uiState.value.isSimWalking) {
                    _uiState.update {
                        it.copy(
                            lat = fix.lat,
                            lon = fix.lon,
                            hasGpsFix = true,
                        )
                    }
                    refreshVisibleFogCells()
                }
            }
        }

        viewModelScope.launch {
            TrackingStateBus.discoveries.collect { poi ->
                showDiscoveryBanner(poi)
            }
        }
    }

    fun updateAzimuth(degrees: Float) {
        _uiState.update { it.copy(azimuthDegrees = degrees) }
    }

    fun adjustZoom(delta: Float) {
        _uiState.update { state ->
            val nextZoom = (state.zoom + delta).coerceIn(state.minZoom, state.maxZoom)
            state.copy(zoom = nextZoom)
        }
        refreshVisibleFogCells()
    }

    fun toggleHeadingUp() {
        _uiState.update { it.copy(headingUp = !it.headingUp) }
    }

    /**
     * Indoor demo walk: walks smoothly toward the nearest undiscovered '?' POI so you can
     * verify fog-of-war clearing, '?' discovery, and Pixel Watch 3 haptics at your desk.
     */
    fun toggleSimWalk() {
        if (simWalkJob?.isActive == true) {
            simWalkJob?.cancel()
            simWalkJob = null
            _uiState.update { it.copy(isSimWalking = false) }
            return
        }

        _uiState.update { it.copy(isSimWalking = true) }
        simWalkJob = viewModelScope.launch(Dispatchers.Default) {
            var angleRad = 0.0
            while (isActive) {
                val state = _uiState.value
                val target = state.nearestUndiscovered?.first
                val stepLat: Double
                val stepLon: Double

                if (target != null) {
                    val bearingRad = Math.toRadians(
                        MercatorMath.bearingDegrees(state.lat, state.lon, target.lat, target.lon)
                            .toDouble()
                    )
                    // ~14 m per step (~2x walking speed for snappy indoor testing)
                    val stepDegLat = 14.0 / 111_320.0
                    val cosLat = cos(Math.toRadians(state.lat)).coerceAtLeast(0.1)
                    stepLat = state.lat + cos(bearingRad) * stepDegLat
                    stepLon = state.lon + sin(bearingRad) * (stepDegLat / cosLat)
                    _uiState.update { it.copy(azimuthDegrees = Math.toDegrees(bearingRad).toFloat()) }
                } else {
                    angleRad += 0.25
                    stepLat = state.lat + cos(angleRad) * 0.00010
                    stepLon = state.lon + sin(angleRad) * 0.00014
                }

                _uiState.update { it.copy(lat = stepLat, lon = stepLon) }
                val step = simFogEngine.onPositionUpdate(stepLat, stepLon)
                if (step.newlyDiscoveredPois.isNotEmpty()) {
                    triggerLocalHaptic()
                    step.newlyDiscoveredPois.forEach { showDiscoveryBanner(it) }
                }
                refreshVisibleFogCells()
                delay(700L)
            }
        }
    }

    private fun refreshVisibleFogCells() {
        val state = _uiState.value
        viewModelScope.launch(Dispatchers.IO) {
            // Query a generous box around the viewport (~350 px radius at current zoom)
            val halfSpanMeters = MercatorMath.metersPerPixel(state.lat, state.zoom.toDouble()) * 320.0
            val dLat = halfSpanMeters / 111_320.0
            val cosLat = cos(Math.toRadians(state.lat)).coerceAtLeast(0.1)
            val dLon = dLat / cosLat

            val nw = MercatorMath.latLonToFogCell(state.lat + dLat, state.lon - dLon)
            val se = MercatorMath.latLonToFogCell(state.lat - dLat, state.lon + dLon)

            val cells = dao.getVisitedCellsInBox(
                minGx = minOf(nw.gx, se.gx),
                maxGx = maxOf(nw.gx, se.gx),
                minGy = minOf(nw.gy, se.gy),
                maxGy = maxOf(nw.gy, se.gy),
            )
            _uiState.update { it.copy(visibleFogCells = cells) }
        }
    }

    private fun showDiscoveryBanner(poi: PoiEntity) {
        _uiState.update { it.copy(activeDiscovery = poi) }
        bannerDismissJob?.cancel()
        bannerDismissJob = viewModelScope.launch {
            delay(4_500L)
            _uiState.update { current ->
                if (current.activeDiscovery?.id == poi.id) current.copy(activeDiscovery = null)
                else current
            }
        }
    }

    private fun triggerLocalHaptic() {
        val vm = getApplication<Application>().getSystemService(VibratorManager::class.java) ?: return
        vm.defaultVibrator.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 120), -1)
        )
    }

    override fun onCleared() {
        simWalkJob?.cancel()
        bannerDismissJob?.cancel()
        tileReader?.close()
        tileReader = null
        super.onCleared()
    }
}

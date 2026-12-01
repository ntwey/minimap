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
import com.ntwey.minimap.data.routing.LatLon
import com.ntwey.minimap.data.routing.WalkGraph
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.routing.WalkRouter
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogConfig
import com.ntwey.minimap.location.FogDiscoveryEngine
import com.ntwey.minimap.location.SimFogStore
import com.ntwey.minimap.location.TrackingMode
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
    val activeRoute: WalkRoute? = null,
    val nextStepBearingDegrees: Float? = null,
    val activeDiscovery: PoiEntity? = null,
) {
    val discoveredCount: Int get() = pois.count { it.discovered }
    val totalPoiCount: Int get() = pois.size

    val interestedPoi: PoiEntity?
        get() = interestedPoiId?.let { id -> pois.firstOrNull { it.id == id && !it.discovered } }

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

    private val _uiState = MutableStateFlow(MinimapUiState())
    val uiState: StateFlow<MinimapUiState> = _uiState.asStateFlow()

    private val _tileReader = MutableStateFlow<MBTilesReader?>(null)
    val tileReader: StateFlow<MBTilesReader?> = _tileReader.asStateFlow()

    @Volatile
    private var walkGraph: WalkGraph? = null

    @Volatile
    private var simFogStore: SimFogStore? = null

    @Volatile
    private var dbPois: List<PoiEntity> = emptyList()

    @Volatile
    private var activeCitySlug: String? = null

    @Volatile
    private var activeBounds: MBTilesReader.Bounds? = null

    private var packInitialLat: Double = CityPackLoader.DEFAULT_LAT
    private var packInitialLon: Double = CityPackLoader.DEFAULT_LON
    private var hasLoadedInitialPack: Boolean = false

    @Volatile
    private var lastPackSignature: String? = null
    private var loadPackJob: Job? = null
    private var walkGraphJob: Job? = null
    private var simWalkJob: Job? = null
    private var routeJob: Job? = null
    private var fogQueryJob: Job? = null
    private var bannerDismissJob: Job? = null

    init {
        loadCityPack()
        observeDatabaseAndTracking()
    }

    /**
     * Reloads `.mbtiles`, `pois.json`, and `walk_graph.json` automatically if files in
     * `files/maps/` changed since last load (e.g. after `adb push`).
     */
    fun reloadCityPackIfChanged() {
        if (loadPackJob?.isActive == true) return
        viewModelScope.launch(Dispatchers.IO) {
            val sig = computePackSignature()
            if (sig != lastPackSignature) {
                val fix = TrackingStateBus.latestFix.value
                loadCityPack(preferredLat = fix?.lat, preferredLon = fix?.lon)
            }
        }
    }

    private fun computePackSignature(): String {
        val files = cityPackLoader.mapsDirectory().listFiles()?.sortedBy { it.name }.orEmpty()
        return files.joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
    }

    private fun loadCityPack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
    ) {
        loadPackJob?.cancel()
        walkGraphJob?.cancel()
        loadPackJob = viewModelScope.launch {
            lastPackSignature = computePackSignature()

            // Stage 1: Open .mbtiles immediately so offline map tiles appear right away
            val pack = cityPackLoader.openTilePack(
                preferredLat = preferredLat,
                preferredLon = preferredLon,
            )
            val previousReader = _tileReader.value
            _tileReader.value = pack.reader
            previousReader?.close()
            walkGraph = null
            lastRoutedPoiId = null
            activeCitySlug = pack.activeCitySlug
            activeBounds = pack.activeBounds
            packInitialLat = pack.initialLat
            packInitialLon = pack.initialLon

            val readerMin = (pack.reader?.metadata?.minZoom ?: 13).toFloat()
            val readerMax = (pack.reader?.metadata?.maxZoom ?: 17).toFloat()
            val minZ = minOf(readerMin, 12.5f)
            val maxZ = maxOf(readerMax + 2.5f, 19.5f)
            val isFirstLoad = !hasLoadedInitialPack
            hasLoadedInitialPack = true

            _uiState.update { state ->
                val targetZoom = if (isFirstLoad) {
                    MinimapUiState.DEFAULT_WALKING_ZOOM.coerceIn(minZ, maxZ)
                } else {
                    state.zoom.coerceIn(minZ, maxZ)
                }
                state.copy(
                    lat = if (state.hasGpsFix || state.isSimWalking) state.lat else pack.initialLat,
                    lon = if (state.hasGpsFix || state.isSimWalking) state.lon else pack.initialLon,
                    zoom = targetZoom,
                    minZoom = minZ,
                    maxZoom = maxZ,
                    hasOfflineTiles = pack.reader != null,
                    hasWalkGraph = false,
                    cityName = pack.reader?.metadata?.name ?: "Demo Area",
                )
            }
            publishPoisWithSimOverlay(dbPois)
            refreshVisibleFogCells()

            // Stage 2: Import '?' POIs right after tiles are ready
            cityPackLoader.importPois(pack)

            // Stage 3: Parse pedestrian walk graph asynchronously in background (never blocks tiles/POIs)
            val graphFile = pack.walkGraphFile
            if (graphFile != null) {
                walkGraphJob = viewModelScope.launch {
                    val loadedGraph = cityPackLoader.loadWalkGraph(graphFile)
                    walkGraph = loadedGraph
                    lastRoutedPoiId = null
                    _uiState.update { it.copy(hasWalkGraph = loadedGraph != null) }
                    if (loadedGraph != null) {
                        recomputeActiveRoute(forceFull = true)
                    }
                }
            } else {
                recomputeActiveRoute()
            }
        }
    }

    private fun observeDatabaseAndTracking() {
        viewModelScope.launch {
            dao.observeAllPois().collect { pois ->
                dbPois = pois
                publishPoisWithSimOverlay(pois)
            }
        }

        viewModelScope.launch {
            dao.observeVisitedCellCount().collect {
                refreshVisibleFogCells()
            }
        }

        viewModelScope.launch {
            TrackingStateBus.mode.collect { mode ->
                _uiState.update { it.copy(trackingMode = mode) }
            }
        }

        viewModelScope.launch {
            TrackingStateBus.latestFix.collect { fix ->
                if (fix != null && !_uiState.value.isSimWalking) {
                    val hadFix = _uiState.value.hasGpsFix
                    _uiState.update {
                        it.copy(
                            lat = fix.lat,
                            lon = fix.lon,
                            hasGpsFix = true,
                        )
                    }
                    // If user is outside the currently loaded city pack, see if another pack matches
                    val bounds = activeBounds
                    if ((!hadFix || bounds != null) && (bounds == null || !bounds.contains(fix.lat, fix.lon))) {
                        maybeSwitchCityPackForLocation(fix.lat, fix.lon)
                    }
                    refreshVisibleFogCells()
                    recomputeActiveRoute()
                }
            }
        }

        viewModelScope.launch {
            TrackingStateBus.discoveries.collect { poi ->
                showDiscoveryBanner(poi)
            }
        }
    }

    private var lastPackCheckLat: Double? = null
    private var lastPackCheckLon: Double? = null

    private fun maybeSwitchCityPackForLocation(lat: Double, lon: Double) {
        val prevLat = lastPackCheckLat
        val prevLon = lastPackCheckLon
        if (prevLat != null && prevLon != null &&
            MercatorMath.haversineMeters(prevLat, prevLon, lat, lon) < 500.0
        ) {
            return
        }
        lastPackCheckLat = lat
        lastPackCheckLon = lon
        viewModelScope.launch(Dispatchers.IO) {
            val mbtilesCount = cityPackLoader.mapsDirectory().listFiles { f ->
                f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
            }?.size ?: 0
            if (mbtilesCount > 1) {
                loadCityPack(preferredLat = lat, preferredLon = lon)
            }
        }
    }

    private fun filterPoisForActiveCity(allPois: List<PoiEntity>): List<PoiEntity> {
        val slug = activeCitySlug
        val bounds = activeBounds
        if (slug == null && bounds == null) return allPois

        val filtered = allPois.filter { poi ->
            when {
                slug != null && poi.citySlug == slug -> true
                poi.citySlug.isEmpty() -> bounds == null || bounds.contains(poi.lat, poi.lon)
                else -> false
            }
        }
        return if (filtered.isNotEmpty() || allPois.any { it.citySlug != CityPackLoader.DEMO_CITY_SLUG }) {
            filtered
        } else {
            allPois
        }
    }

    private fun publishPoisWithSimOverlay(basePois: List<PoiEntity>) {
        val cityPois = filterPoisForActiveCity(basePois)
        val simDiscovered = simFogStore?.discoveredPoiIds
        val effectivePois = if (simDiscovered.isNullOrEmpty()) {
            cityPois
        } else {
            cityPois.map { poi ->
                val simTs = simDiscovered[poi.id]
                if (simTs != null && !poi.discovered) {
                    poi.copy(discovered = true, discoveredAt = simTs)
                } else {
                    poi
                }
            }
        }

        _uiState.update { state ->
            val stillUndiscovered = state.interestedPoiId?.let { id ->
                effectivePois.any { it.id == id && !it.discovered }
            } ?: false
            state.copy(
                pois = effectivePois,
                interestedPoiId = if (stillUndiscovered) state.interestedPoiId else null,
                activeRoute = if (stillUndiscovered) state.activeRoute else null,
                nextStepBearingDegrees = if (stillUndiscovered) state.nextStepBearingDegrees else null,
            )
        }
    }

    /** Wipe all saved fog-of-war cells and reset every '?' landmark back to undiscovered. */
    fun resetProgress() {
        simWalkJob?.cancel()
        simWalkJob = null
        simFogStore = null
        viewModelScope.launch(Dispatchers.IO) {
            dao.resetProgress()
            TrackingStateBus.emitProgressReset()
            _uiState.update { state ->
                state.copy(
                    isSimWalking = false,
                    visibleFogCells = emptyList(),
                    activeDiscovery = null,
                    interestedPoiId = null,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            refreshVisibleFogCells()
        }
        triggerShortTickHaptic()
    }

    fun updateAzimuth(degrees: Float) {
        _uiState.update { it.copy(azimuthDegrees = degrees) }
    }

    fun updateCompassCalibration(needsCalibration: Boolean) {
        _uiState.update { it.copy(compassNeedsCalibration = needsCalibration) }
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
     * Mark or unmark a specific '?' POI as Interested to display an on-foot street walking route.
     */
    fun toggleInterestedPoi(poiId: String) {
        val current = _uiState.value
        val target = current.pois.firstOrNull { it.id == poiId && !it.discovered }
        if (current.interestedPoiId == poiId || target == null) {
            _uiState.update {
                it.copy(
                    interestedPoiId = null,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            triggerShortTickHaptic()
            return
        }

        _uiState.update { it.copy(interestedPoiId = target.id) }
        triggerShortTickHaptic()
        recomputeActiveRoute()
    }

    /**
     * Quick-toggle Interested target: pins the nearest undiscovered '?' (or clears if one is pinned).
     */
    fun togglePinNearestPoi() {
        val state = _uiState.value
        if (state.interestedPoiId != null) {
            _uiState.update {
                it.copy(
                    interestedPoiId = null,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            triggerShortTickHaptic()
            return
        }

        val nearest = state.nearestUndiscovered?.first ?: return
        _uiState.update { it.copy(interestedPoiId = nearest.id) }
        triggerShortTickHaptic()
        recomputeActiveRoute()
    }

    private var lastRoutedPoiId: String? = null
    private var lastRoutedLat: Double = Double.NaN
    private var lastRoutedLon: Double = Double.NaN

    private fun recomputeActiveRoute(forceFull: Boolean = false) {
        val state = _uiState.value
        val target = state.interestedPoi ?: return
        val start = LatLon(state.lat, state.lon)
        val goal = LatLon(target.lat, target.lon)

        // Reuse the existing street route (just advancing the start & bearing) while on-route
        val existing = state.activeRoute
        if (!forceFull &&
            existing != null &&
            existing.isStreetRouted &&
            lastRoutedPoiId == target.id &&
            !lastRoutedLat.isNaN()
        ) {
            val movedMeters = MercatorMath.haversineMeters(lastRoutedLat, lastRoutedLon, start.lat, start.lon)
            val offRouteMeters = WalkRouter.distanceToRouteMeters(start, existing)
            if (offRouteMeters <= OFF_ROUTE_REROUTE_M && movedMeters <= PERIODIC_REROUTE_M) {
                val advanced = WalkRouter.advanceRouteFrom(start, existing)
                val bearing = WalkRouter.nextGuidanceBearing(start, advanced)
                _uiState.update { current ->
                    if (current.interestedPoiId != target.id) current
                    else current.copy(
                        activeRoute = advanced,
                        nextStepBearingDegrees = bearing,
                    )
                }
                return
            }
        }

        val graphSnapshot = walkGraph
        routeJob?.cancel()
        routeJob = viewModelScope.launch(Dispatchers.Default) {
            val route = WalkRouter.findRoute(
                graph = graphSnapshot,
                start = start,
                goal = goal,
                isCancelled = { !isActive },
            )
            if (!isActive) return@launch
            val bearing = WalkRouter.nextGuidanceBearing(start, route)
            lastRoutedPoiId = target.id
            lastRoutedLat = start.lat
            lastRoutedLon = start.lon
            _uiState.update { current ->
                if (current.interestedPoiId != target.id) current
                else current.copy(
                    activeRoute = route,
                    nextStepBearingDegrees = bearing,
                )
            }
        }
    }

    companion object {
        private const val OFF_ROUTE_REROUTE_M = 25.0
        private const val PERIODIC_REROUTE_M = 50.0
        private const val MAX_RENDERED_FOG_CELLS = 1500
    }

    /**
     * Indoor demo walk: follows the active street walking route (if a '?' is marked Interested)
     * or walks toward the nearest undiscovered '?' so you can test navigation & discovery indoors.
     *
     * Runs strictly in memory via [SimFogStore] so indoor testing never alters saved Room fog
     * or permanently marks real landmarks as discovered.
     */
    fun toggleSimWalk() {
        if (simWalkJob?.isActive == true) {
            simWalkJob?.cancel()
            simWalkJob = null
            simFogStore = null

            val realFix = TrackingStateBus.latestFix.value
            _uiState.update { state ->
                state.copy(
                    isSimWalking = false,
                    lat = realFix?.lat ?: packInitialLat,
                    lon = realFix?.lon ?: packInitialLon,
                    hasGpsFix = realFix != null,
                )
            }
            publishPoisWithSimOverlay(dbPois)
            refreshVisibleFogCells()
            recomputeActiveRoute()
            return
        }

        val ephemeralStore = SimFogStore(dao)
        val ephemeralEngine = FogDiscoveryEngine(ephemeralStore)
        simFogStore = ephemeralStore

        _uiState.update { it.copy(isSimWalking = true) }
        simWalkJob = viewModelScope.launch(Dispatchers.Default) {
            var angleRad = 0.0
            var simClockMs = System.currentTimeMillis()
            while (isActive) {
                val state = _uiState.value
                val routeBearing = state.nextStepBearingDegrees
                val target = state.interestedPoi ?: state.nearestUndiscovered?.first
                val stepLat: Double
                val stepLon: Double

                if (routeBearing != null || target != null) {
                    val deg = routeBearing ?: MercatorMath.bearingDegrees(
                        state.lat, state.lon, target!!.lat, target.lon
                    )
                    val bearingRad = Math.toRadians(deg.toDouble())
                    // ~14 m per step (~2x walking speed visually, 10 s synthetic walk time -> 1.4 m/s)
                    val stepDegLat = 14.0 / 111_320.0
                    val cosLat = cos(Math.toRadians(state.lat)).coerceAtLeast(0.1)
                    stepLat = state.lat + cos(bearingRad) * stepDegLat
                    stepLon = state.lon + sin(bearingRad) * (stepDegLat / cosLat)
                    _uiState.update { it.copy(azimuthDegrees = deg) }
                } else {
                    angleRad += 0.25
                    stepLat = state.lat + cos(angleRad) * 0.00010
                    stepLon = state.lon + sin(angleRad) * 0.00014
                }

                simClockMs += 10_000L
                _uiState.update { it.copy(lat = stepLat, lon = stepLon) }
                val step = ephemeralEngine.onPositionUpdate(stepLat, stepLon, simClockMs)
                if (step.newlyDiscoveredPois.isNotEmpty()) {
                    publishPoisWithSimOverlay(dbPois)
                    triggerDiscoveryHaptic()
                    step.newlyDiscoveredPois.forEach { showDiscoveryBanner(it) }
                }
                refreshVisibleFogCells()
                recomputeActiveRoute()
                delay(700L)
            }
        }
    }

    private fun refreshVisibleFogCells() {
        val state = _uiState.value
        val activeSimStore = simFogStore
        fogQueryJob?.cancel()
        fogQueryJob = viewModelScope.launch(Dispatchers.IO) {
            val halfSpanMeters =
                MercatorMath.metersPerPixel(state.lat, state.zoom.toDouble()) * 360.0 +
                    FogConfig.REVEAL_RADIUS_METERS
            val dLat = halfSpanMeters / 111_320.0
            val cosLat = cos(Math.toRadians(state.lat)).coerceAtLeast(0.1)
            val dLon = dLat / cosLat

            val nw = MercatorMath.latLonToFogCell(state.lat + dLat, state.lon - dLon)
            val se = MercatorMath.latLonToFogCell(state.lat - dLat, state.lon + dLon)
            val minGx = minOf(nw.gx, se.gx)
            val maxGx = maxOf(nw.gx, se.gx)
            val minGy = minOf(nw.gy, se.gy)
            val maxGy = maxOf(nw.gy, se.gy)

            val dbCells = dao.getVisitedCellsInBox(
                minGx = minGx,
                maxGx = maxGx,
                minGy = minGy,
                maxGy = maxGy,
            )

            val combined = if (activeSimStore == null) {
                dbCells
            } else {
                val merged = LinkedHashSet<VisitedCellEntity>(dbCells.size + activeSimStore.cells.size)
                merged.addAll(dbCells)
                for (cell in activeSimStore.cells) {
                    if (cell.gx in minGx..maxGx && cell.gy in minGy..maxGy) {
                        merged.add(cell)
                    }
                }
                merged.toList()
            }
            val displayCells = coarsenFogCells(combined, state.zoom)
            _uiState.update { it.copy(visibleFogCells = displayCells) }
        }
    }

    /**
     * At wide zoom levels (below Z15.5), adjacent 6.5 m fog cells overlap into the exact same
     * pixels. Bucketing them into 2x2 or 4x4 clusters keeps Canvas drawing fast and bounded.
     */
    private fun coarsenFogCells(
        cells: List<VisitedCellEntity>,
        zoom: Float,
    ): List<VisitedCellEntity> {
        val shift = when {
            zoom < 14.0f -> 2 // 4x4 cell clusters (~26 m)
            zoom < 15.5f -> 1 // 2x2 cell clusters (~13 m)
            else -> 0
        }
        if (shift == 0 && cells.size <= MAX_RENDERED_FOG_CELLS) return cells

        val halfBucket = if (shift > 0) 1 shl (shift - 1) else 0
        val seen = HashSet<Long>(minOf(cells.size, MAX_RENDERED_FOG_CELLS))
        val out = ArrayList<VisitedCellEntity>(minOf(cells.size, MAX_RENDERED_FOG_CELLS))
        for (cell in cells) {
            val bx = cell.gx shr shift
            val by = cell.gy shr shift
            val key = (bx.toLong() shl 32) or (by.toLong() and 0xFFFF_FFFFL)
            if (seen.add(key)) {
                out.add(
                    if (shift == 0) cell
                    else VisitedCellEntity((bx shl shift) + halfBucket, (by shl shift) + halfBucket)
                )
                if (out.size >= MAX_RENDERED_FOG_CELLS) break
            }
        }
        return out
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

    private fun triggerShortTickHaptic() {
        val vm = getApplication<Application>().getSystemService(VibratorManager::class.java) ?: return
        vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(30L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun triggerDiscoveryHaptic() {
        val vm = getApplication<Application>().getSystemService(VibratorManager::class.java) ?: return
        vm.defaultVibrator.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 120), -1)
        )
    }

    override fun onCleared() {
        loadPackJob?.cancel()
        walkGraphJob?.cancel()
        simWalkJob?.cancel()
        routeJob?.cancel()
        fogQueryJob?.cancel()
        bannerDismissJob?.cancel()
        _tileReader.value?.close()
        _tileReader.value = null
        super.onCleared()
    }
}

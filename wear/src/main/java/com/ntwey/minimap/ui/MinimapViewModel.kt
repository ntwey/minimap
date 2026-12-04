package com.ntwey.minimap.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ntwey.minimap.data.AppSettings
import com.ntwey.minimap.data.CityPackLoader
import com.ntwey.minimap.data.SettingsStore
import com.ntwey.minimap.data.SharedPrefsSettingsStore
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.data.db.MinimapDao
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
import com.ntwey.minimap.location.HapticPatterns
import com.ntwey.minimap.location.ProximitySonarEngine
import com.ntwey.minimap.location.SimFogStore
import com.ntwey.minimap.location.TrackingMode
import com.ntwey.minimap.location.TrackingStateBus
import com.ntwey.minimap.location.TurnCue
import com.ntwey.minimap.location.TurnDirection
import com.ntwey.minimap.location.TurnHapticDeduplicator
import com.ntwey.minimap.location.TurnNavigationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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
    val workoutMetrics: com.ntwey.minimap.health.WalkWorkoutMetrics = com.ntwey.minimap.health.WalkWorkoutMetrics(),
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

private class AndroidCityPackDataSource(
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

/**
 * Main-thread-confined state & job coordinator for the minimap screen.
 *
 * Threading invariant (fixes B1):
 * - Every mutable field and [Job] handle is read and written exclusively on [scope]'s dispatcher
 *   (Main in production, `TestDispatcher` in unit tests).
 * - Heavy disk I/O and CPU-bound routing/fog work hop to [ioDispatcher] / [defaultDispatcher] via
 *   `withContext(...)` and return results to [scope] before mutating controller state.
 */
internal class MinimapController(
    private val scope: CoroutineScope,
    private val dao: MinimapDao,
    private val packSource: CityPackDataSource,
    private val settingsStore: SettingsStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onShortTickHaptic: () -> Unit = {},
    private val onDiscoveryHaptic: () -> Unit = {},
    private val onTurnHaptic: (TurnDirection) -> Unit = {},
    private val onSonarHaptic: (Float) -> Unit = {},
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val initialSettings = settingsStore?.load() ?: AppSettings()
    private val _uiState = MutableStateFlow(
        MinimapUiState(
            zoom = initialSettings.savedZoom ?: MinimapUiState.DEFAULT_WALKING_ZOOM,
            headingUp = initialSettings.headingUp,
            interestedPoiId = initialSettings.savedInterestedPoiId,
            settings = initialSettings,
        )
    )
    val uiState: StateFlow<MinimapUiState> = _uiState.asStateFlow()

    private val _tileReader = MutableStateFlow<MBTilesReader?>(null)
    val tileReader: StateFlow<MBTilesReader?> = _tileReader.asStateFlow()

    // Dedicated compass flow so 16 Hz heading updates never recompose MinimapScreen pills (fixes P1)
    private val _azimuthDegrees = MutableStateFlow(0f)
    val azimuthDegrees: StateFlow<Float> = _azimuthDegrees.asStateFlow()

    // All mutable fields below are confined strictly to `scope` (Main thread).
    private val turnDeduplicator = TurnHapticDeduplicator()
    private val proximitySonar = ProximitySonarEngine()
    private var walkGraph: WalkGraph? = null
    private var simFogStore: SimFogStore? = null
    private var dbPois: List<PoiEntity> = emptyList()
    private var activeCitySlug: String? = null
    private var activeBounds: MBTilesReader.Bounds? = null
    private var packInitialLat: Double = CityPackLoader.DEFAULT_LAT
    private var packInitialLon: Double = CityPackLoader.DEFAULT_LON
    private var hasLoadedInitialPack: Boolean = false
    private var lastPackSignature: String? = null
    private var lastPackCheckLat: Double? = null
    private var lastPackCheckLon: Double? = null
    private var lastRoutedPoiId: String? = null
    private var lastRoutedLat: Double = Double.NaN
    private var lastRoutedLon: Double = Double.NaN

    private var signatureCheckJob: Job? = null
    private var packSwitchCheckJob: Job? = null
    private var loadPackJob: Job? = null
    private var walkGraphJob: Job? = null
    private var simWalkJob: Job? = null
    private var routeJob: Job? = null
    private var fogQueryJob: Job? = null
    private var statsJob: Job? = null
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
        if (loadPackJob?.isActive == true || signatureCheckJob?.isActive == true) return
        signatureCheckJob = scope.launch {
            val sig = withContext(ioDispatcher) { packSource.computePackSignature() }
            if (sig != lastPackSignature && loadPackJob?.isActive != true) {
                val fix = TrackingStateBus.latestFix.value
                loadCityPack(
                    preferredLat = fix?.lat,
                    preferredLon = fix?.lon,
                    precomputedSignature = sig,
                )
            }
        }
    }

    private fun loadCityPack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
        precomputedSignature: String? = null,
    ) {
        loadPackJob?.cancel()
        walkGraphJob?.cancel()
        loadPackJob = scope.launch {
            lastPackSignature = precomputedSignature
                ?: withContext(ioDispatcher) { packSource.computePackSignature() }
            val cities = withContext(ioDispatcher) { packSource.listAvailableCitySlugs() }
            val forcedCitySlug = _uiState.value.settings.selectedCitySlug

            // Stage 1: Open .mbtiles immediately so offline map tiles appear right away
            var openedReader: MBTilesReader? = null
            val pack = try {
                withContext(ioDispatcher) {
                    packSource.openTilePack(
                        preferredLat = preferredLat,
                        preferredLon = preferredLon,
                        preferredCitySlug = forcedCitySlug,
                    ).also { openedReader = it.reader }
                }
            } catch (cancelled: CancellationException) {
                openedReader?.close()
                throw cancelled
            }

            val previousReader = _tileReader.value
            _tileReader.value = pack.reader
            if (previousReader != null) {
                // Defer close by ~1 frame so Compose finishes drawing with the new reader (fixes B7)
                scope.launch {
                    delay(32L)
                    previousReader.close()
                }
            }
            walkGraph = null
            clearRouteTrackingState()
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
                    (state.settings.savedZoom ?: MinimapUiState.DEFAULT_WALKING_ZOOM).coerceIn(minZ, maxZ)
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
                    availableCities = cities,
                )
            }
            publishPoisWithSimOverlay(dbPois)
            refreshVisibleFogCells()

            // Stage 2: Import '?' POIs right after tiles are ready
            withContext(ioDispatcher) { packSource.importPois(pack) }

            // Stage 3: Parse pedestrian walk graph asynchronously in background (never blocks tiles/POIs)
            val graphFile = pack.walkGraphFile
            if (graphFile != null) {
                walkGraphJob = scope.launch {
                    val loadedGraph = withContext(defaultDispatcher) {
                        packSource.loadWalkGraph(graphFile)
                    }
                    walkGraph = loadedGraph
                    clearRouteTrackingState()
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
        scope.launch {
            dao.observeAllPois().collect { pois ->
                dbPois = pois
                publishPoisWithSimOverlay(pois)
            }
        }

        scope.launch {
            dao.observeVisitedCellMaxRowId().collect {
                refreshVisibleFogCells(debounceMs = 80L)
                refreshExplorationStats()
            }
        }

        scope.launch {
            TrackingStateBus.mode.collect { mode ->
                _uiState.update { it.copy(trackingMode = mode) }
            }
        }

        scope.launch {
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
                    evaluateProximitySonar()
                }
            }
        }

        scope.launch {
            TrackingStateBus.discoveries.collect { poi ->
                showDiscoveryBanner(poi)
            }
        }

        scope.launch {
            TrackingStateBus.cityPackSynced.collect {
                reloadCityPackIfChanged()
            }
        }

        scope.launch {
            TrackingStateBus.workoutMetrics.collect { metrics ->
                _uiState.update { it.copy(workoutMetrics = metrics) }
            }
        }
    }

    private fun maybeSwitchCityPackForLocation(lat: Double, lon: Double) {
        val prevLat = lastPackCheckLat
        val prevLon = lastPackCheckLon
        if (prevLat != null && prevLon != null &&
            MercatorMath.haversineMeters(prevLat, prevLon, lat, lon) < 500.0
        ) {
            return
        }
        if (packSwitchCheckJob?.isActive == true) return
        lastPackCheckLat = lat
        lastPackCheckLon = lon
        packSwitchCheckJob = scope.launch {
            val mbtilesCount = withContext(ioDispatcher) { packSource.countMbtilesFiles() }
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

        var shouldRecomputeRestoredRoute = false
        _uiState.update { state ->
            val waitingForInitialPois = effectivePois.isEmpty() && state.interestedPoiId != null
            val stillValidTarget = waitingForInitialPois || (state.interestedPoiId?.let { id ->
                effectivePois.any { it.id == id && (state.allowDiscoveredTarget || !it.discovered) }
            } ?: false)
            if (!stillValidTarget && state.interestedPoiId != null) {
                routeJob?.cancel()
                clearRouteTrackingState()
            } else if (!waitingForInitialPois && stillValidTarget && state.activeRoute == null) {
                shouldRecomputeRestoredRoute = true
            }
            state.copy(
                pois = effectivePois,
                interestedPoiId = if (stillValidTarget) state.interestedPoiId else null,
                allowDiscoveredTarget = if (stillValidTarget) state.allowDiscoveredTarget else false,
                activeRoute = if (stillValidTarget) state.activeRoute else null,
                nextStepBearingDegrees = if (stillValidTarget) state.nextStepBearingDegrees else null,
            )
        }
        if (shouldRecomputeRestoredRoute) {
            recomputeActiveRoute(forceFull = true)
        }
        refreshExplorationStats()
    }

    /** Wipe all saved fog-of-war cells and reset every '?' landmark back to undiscovered. */
    fun resetProgress() {
        simWalkJob?.cancel()
        simWalkJob = null
        simFogStore = null
        routeJob?.cancel()
        fogQueryJob?.cancel()
        statsJob?.cancel()
        bannerDismissJob?.cancel()
        clearRouteTrackingState()
        publishPoisWithSimOverlay(dbPois)

        scope.launch {
            withContext(ioDispatcher) { dao.resetProgress() }
            TrackingStateBus.emitProgressReset()
            publishPoisWithSimOverlay(dbPois)
            _uiState.update { state ->
                state.copy(
                    isSimWalking = false,
                    visibleFogCells = emptyList(),
                    activeDiscovery = null,
                    interestedPoiId = null,
                    allowDiscoveredTarget = false,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            refreshVisibleFogCells()
            refreshExplorationStats()
        }
        onShortTickHaptic()
    }

    fun updateAzimuth(degrees: Float) {
        _azimuthDegrees.value = degrees
    }

    fun updateCompassCalibration(needsCalibration: Boolean) {
        _uiState.update { it.copy(compassNeedsCalibration = needsCalibration) }
    }

    fun adjustZoom(delta: Float) {
        _uiState.update { state ->
            val nextZoom = (state.zoom + delta).coerceIn(state.minZoom, state.maxZoom)
            state.copy(zoom = nextZoom)
        }
        persistMapState()
        refreshVisibleFogCells(debounceMs = 80L)
    }

    fun toggleHeadingUp() {
        _uiState.update { it.copy(headingUp = !it.headingUp) }
        persistMapState()
    }

    /**
     * Mark or unmark a specific '?' POI as Interested to display an on-foot street walking route.
     */
    fun toggleInterestedPoi(poiId: String) {
        val current = _uiState.value
        val target = current.pois.firstOrNull { it.id == poiId && !it.discovered }
        if (current.interestedPoiId == poiId || target == null) {
            routeJob?.cancel()
            clearRouteTrackingState()
            _uiState.update {
                it.copy(
                    interestedPoiId = null,
                    allowDiscoveredTarget = false,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            persistMapState()
            onShortTickHaptic()
            return
        }

        _uiState.update {
            it.copy(
                interestedPoiId = target.id,
                allowDiscoveredTarget = false,
            )
        }
        persistMapState()
        onShortTickHaptic()
        recomputeActiveRoute(forceFull = true)
    }

    /**
     * Pin any POI (including an already-discovered landmark from the Landmark Codex) for
     * on-foot street route guidance ("Guide me back").
     */
    fun guideToPoi(poiId: String) {
        val target = _uiState.value.pois.firstOrNull { it.id == poiId } ?: return
        _uiState.update {
            it.copy(
                interestedPoiId = target.id,
                allowDiscoveredTarget = target.discovered,
            )
        }
        persistMapState()
        onShortTickHaptic()
        recomputeActiveRoute(forceFull = true)
    }

    /**
     * Quick-toggle Interested target: pins the nearest undiscovered '?' (or clears if one is pinned).
     */
    fun togglePinNearestPoi() {
        val state = _uiState.value
        if (state.interestedPoiId != null) {
            routeJob?.cancel()
            clearRouteTrackingState()
            _uiState.update {
                it.copy(
                    interestedPoiId = null,
                    allowDiscoveredTarget = false,
                    activeRoute = null,
                    nextStepBearingDegrees = null,
                )
            }
            persistMapState()
            onShortTickHaptic()
            return
        }

        val nearest = state.nearestUndiscovered?.first ?: return
        _uiState.update {
            it.copy(
                interestedPoiId = nearest.id,
                allowDiscoveredTarget = false,
            )
        }
        persistMapState()
        onShortTickHaptic()
        recomputeActiveRoute(forceFull = true)
    }

    private fun persistMapState() {
        val state = _uiState.value
        val updatedSettings = state.settings.copy(
            headingUp = state.headingUp,
            savedZoom = state.zoom,
            savedInterestedPoiId = state.interestedPoiId,
        )
        if (updatedSettings != state.settings) {
            settingsStore?.save(updatedSettings)
            _uiState.update { it.copy(settings = updatedSettings) }
        }
    }

    private fun clearRouteTrackingState() {
        lastRoutedPoiId = null
        lastRoutedLat = Double.NaN
        lastRoutedLon = Double.NaN
        turnDeduplicator.reset()
        _uiState.update { if (it.upcomingTurn == null) it else it.copy(upcomingTurn = null) }
    }

    private fun evaluateProximitySonar() {
        val nearestDist = _uiState.value.nearestUndiscovered?.second
        val intensity = proximitySonar.intensityForDistance(nearestDist)
        if (_uiState.value.sonarIntensity != intensity) {
            _uiState.update { it.copy(sonarIntensity = intensity) }
        }
        val pulse = proximitySonar.pollPulseIntensity(nearestDist, clockMs())
        if (pulse != null) {
            onSonarHaptic(pulse)
        }
    }

    private fun publishRouteAndTurn(
        targetId: String,
        route: WalkRoute,
        bearing: Float,
    ) {
        val turnCue = TurnNavigationEngine.detectUpcomingTurn(route)
        _uiState.update { current ->
            if (current.interestedPoiId != targetId) current
            else current.copy(
                activeRoute = route,
                nextStepBearingDegrees = bearing,
                upcomingTurn = turnCue,
            )
        }
        if (turnDeduplicator.shouldAlert(turnCue) && turnCue != null) {
            onTurnHaptic(turnCue.direction)
        }
    }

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
                routeJob?.cancel()
                val advanced = WalkRouter.advanceRouteFrom(start, existing)
                val bearing = WalkRouter.nextGuidanceBearing(start, advanced)
                publishRouteAndTurn(target.id, advanced, bearing)
                return
            }
        }

        val graphSnapshot = walkGraph
        val targetId = target.id
        routeJob?.cancel()
        routeJob = scope.launch {
            val (route, bearing) = withContext(defaultDispatcher) {
                val computed = WalkRouter.findRoute(
                    graph = graphSnapshot,
                    start = start,
                    goal = goal,
                    isCancelled = { !isActive },
                )
                computed to WalkRouter.nextGuidanceBearing(start, computed)
            }
            if (_uiState.value.interestedPoiId != targetId) return@launch
            lastRoutedPoiId = targetId
            lastRoutedLat = start.lat
            lastRoutedLon = start.lon
            publishRouteAndTurn(targetId, route, bearing)
        }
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
        simWalkJob = scope.launch {
            var angleRad = 0.0
            var simClockMs = System.currentTimeMillis()
            while (isActive && simFogStore === ephemeralStore) {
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
                    _azimuthDegrees.value = deg
                } else {
                    angleRad += 0.25
                    stepLat = state.lat + cos(angleRad) * 0.00010
                    stepLon = state.lon + sin(angleRad) * 0.00014
                }

                simClockMs += 10_000L
                _uiState.update { it.copy(lat = stepLat, lon = stepLon) }

                val step = withContext(defaultDispatcher) {
                    ephemeralEngine.onPositionUpdate(stepLat, stepLon, simClockMs)
                }
                if (simFogStore !== ephemeralStore) break

                if (step.newlyDiscoveredPois.isNotEmpty()) {
                    publishPoisWithSimOverlay(dbPois)
                    onDiscoveryHaptic()
                    step.newlyDiscoveredPois.forEach { showDiscoveryBanner(it) }
                }
                if (step.newCells.isNotEmpty()) {
                    refreshExplorationStats()
                }
                refreshVisibleFogCells()
                recomputeActiveRoute()
                delay(700L)
            }
        }
    }

    private fun refreshVisibleFogCells(debounceMs: Long = 0L) {
        fogQueryJob?.cancel()
        fogQueryJob = scope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val state = _uiState.value
            val snapLat = state.lat
            val snapLon = state.lon
            val snapZoom = state.zoom
            val simSnapshot = simFogStore?.cells?.toList()
            val displayCells = withContext(ioDispatcher) {
                val halfSpanMeters =
                    MercatorMath.metersPerPixel(snapLat, snapZoom.toDouble()) * 360.0 +
                        FogConfig.REVEAL_RADIUS_METERS
                val dLat = halfSpanMeters / 111_320.0
                val cosLat = cos(Math.toRadians(snapLat)).coerceAtLeast(0.1)
                val dLon = dLat / cosLat

                val nw = MercatorMath.latLonToFogCell(snapLat + dLat, snapLon - dLon)
                val se = MercatorMath.latLonToFogCell(snapLat - dLat, snapLon + dLon)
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

                val combined = if (simSnapshot.isNullOrEmpty()) {
                    dbCells
                } else {
                    val merged = LinkedHashSet<VisitedCellEntity>(dbCells.size + simSnapshot.size)
                    merged.addAll(dbCells)
                    for (cell in simSnapshot) {
                        if (cell.gx in minGx..maxGx && cell.gy in minGy..maxGy) {
                            merged.add(cell)
                        }
                    }
                    merged.toList()
                }
                coarsenFogCells(combined, snapZoom)
            }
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
        bannerDismissJob = scope.launch {
            delay(4_500L)
            _uiState.update { current ->
                if (current.activeDiscovery?.id == poi.id) current.copy(activeDiscovery = null)
                else current
            }
        }
    }

    private fun refreshExplorationStats() {
        val state = _uiState.value
        val poisSnapshot = state.pois
        val boundsSnapshot = activeBounds
        val refLat = state.lat
        val simCellsSnapshot = simFogStore?.cells?.toList().orEmpty()

        statsJob?.cancel()
        statsJob = scope.launch {
            val stats = withContext(ioDispatcher) {
                val box = boundsSnapshot?.let { ExplorationStatsCalculator.boundsToFogCellBox(it) }
                val dbCellCount = if (box != null) {
                    dao.countVisitedCellsInBox(box.minGx, box.maxGx, box.minGy, box.maxGy)
                } else {
                    dao.countVisitedCellsInBox(0, MercatorMath.FOG_GRID_SIZE - 1, 0, MercatorMath.FOG_GRID_SIZE - 1)
                }
                val dbMacroBlocks = if (box != null) {
                    dao.countVisitedMacroBlocksInBox(box.minGx, box.maxGx, box.minGy, box.maxGy)
                } else {
                    0
                }

                // Include in-memory SIM cells when previewing indoors so stats respond live
                val extraSimCells = if (box != null) {
                    simCellsSnapshot.count { it.gx in box.minGx..box.maxGx && it.gy in box.minGy..box.maxGy }
                } else {
                    simCellsSnapshot.size
                }
                val extraSimBlocks = if (box != null && simCellsSnapshot.isNotEmpty()) {
                    val shift = ExplorationStatsCalculator.MACRO_BLOCK_SHIFT
                    val seen = HashSet<Long>()
                    for (cell in simCellsSnapshot) {
                        if (cell.gx in box.minGx..box.maxGx && cell.gy in box.minGy..box.maxGy) {
                            val key = ((cell.gx shr shift).toLong() shl 32) or
                                ((cell.gy shr shift).toLong() and 0xFFFF_FFFFL)
                            seen.add(key)
                        }
                    }
                    seen.size
                } else {
                    0
                }

                ExplorationStatsCalculator.compute(
                    pois = poisSnapshot,
                    bounds = boundsSnapshot,
                    visitedCellsInArea = dbCellCount + extraSimCells,
                    visitedMacroBlocksInArea = dbMacroBlocks + extraSimBlocks,
                    referenceLat = refLat,
                )
            }
            val quests = QuestEngine.buildQuests(poisSnapshot, stats)
            val daily = QuestEngine.buildDailyMystery(
                pois = poisSnapshot,
                epochDay = clockMs() / 86_400_000L,
            )
            _uiState.update {
                it.copy(
                    explorationStats = stats,
                    quests = quests,
                    dailyMystery = daily,
                )
            }
        }
    }

    fun updateSettings(next: AppSettings) {
        settingsStore?.save(next)
        _uiState.update { state ->
            state.copy(
                settings = next,
                sonarIntensity = if (next.sonarEnabled) state.sonarIntensity else 0f,
            )
        }
        if (next.hapticsEnabled) {
            onShortTickHaptic()
        }
    }

    fun selectCityPack(slug: String?) {
        val updated = _uiState.value.settings.copy(selectedCitySlug = slug)
        settingsStore?.save(updated)
        _uiState.update { it.copy(settings = updated) }
        val fix = TrackingStateBus.latestFix.value
        loadCityPack(preferredLat = fix?.lat, preferredLon = fix?.lon)
        if (updated.hapticsEnabled) {
            onShortTickHaptic()
        }
    }

    fun close() {
        signatureCheckJob?.cancel()
        packSwitchCheckJob?.cancel()
        loadPackJob?.cancel()
        walkGraphJob?.cancel()
        simWalkJob?.cancel()
        routeJob?.cancel()
        fogQueryJob?.cancel()
        statsJob?.cancel()
        bannerDismissJob?.cancel()
        _tileReader.value?.close()
        _tileReader.value = null
    }

    companion object {
        private const val OFF_ROUTE_REROUTE_M = 25.0
        private const val PERIODIC_REROUTE_M = 50.0
        private const val MAX_RENDERED_FOG_CELLS = 1500
    }
}

class MinimapViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getInstance(application)
    private val dao = db.minimapDao()
    private val cityPackLoader = CityPackLoader(application, dao)
    private val settingsStore = SharedPrefsSettingsStore(application)

    private val controller = MinimapController(
        scope = viewModelScope,
        dao = dao,
        packSource = AndroidCityPackDataSource(cityPackLoader),
        settingsStore = settingsStore,
        onShortTickHaptic = {
            if (uiState.value.settings.hapticsEnabled) HapticPatterns.playShortTick(application)
        },
        onDiscoveryHaptic = {
            if (uiState.value.settings.hapticsEnabled) HapticPatterns.playDiscovery(application)
        },
        onTurnHaptic = { dir ->
            if (uiState.value.settings.hapticsEnabled) HapticPatterns.playTurnCue(application, dir)
        },
        onSonarHaptic = { intensity ->
            val cfg = uiState.value.settings
            if (cfg.hapticsEnabled && cfg.sonarEnabled) {
                HapticPatterns.playSonarPulse(application, intensity)
            }
        },
    )

    val uiState: StateFlow<MinimapUiState> = controller.uiState
    val tileReader: StateFlow<MBTilesReader?> = controller.tileReader
    val azimuthDegrees: StateFlow<Float> = controller.azimuthDegrees

    fun reloadCityPackIfChanged() = controller.reloadCityPackIfChanged()
    fun resetProgress() = controller.resetProgress()
    fun updateAzimuth(degrees: Float) = controller.updateAzimuth(degrees)
    fun updateCompassCalibration(needsCalibration: Boolean) = controller.updateCompassCalibration(needsCalibration)
    fun adjustZoom(delta: Float) = controller.adjustZoom(delta)
    fun toggleHeadingUp() = controller.toggleHeadingUp()
    fun toggleInterestedPoi(poiId: String) = controller.toggleInterestedPoi(poiId)
    fun guideToPoi(poiId: String) = controller.guideToPoi(poiId)
    fun togglePinNearestPoi() = controller.togglePinNearestPoi()
    fun toggleSimWalk() = controller.toggleSimWalk()
    fun updateSettings(settings: AppSettings) = controller.updateSettings(settings)
    fun selectCityPack(slug: String?) = controller.selectCityPack(slug)

    override fun onCleared() {
        controller.close()
        super.onCleared()
    }
}

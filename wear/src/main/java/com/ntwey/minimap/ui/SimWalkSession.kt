package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogDiscoveryEngine
import com.ntwey.minimap.location.FogStepResult
import com.ntwey.minimap.location.SimFogStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

internal data class SimWalkStepTarget(
    val lat: Double,
    val lon: Double,
    val bearingDegrees: Float?,
    val nextOrbitAngleRad: Double,
)

/**
 * Owns the ephemeral indoor demo walk session ([SimFogStore] + stepping loop) so indoor testing
 * never mutates Room fog or permanent POI discoveries and stays cleanly separated from
 * `MinimapController` (P2).
 *
 * Confined to the controller's Main-thread [scope].
 */
internal class SimWalkSession(
    private val scope: CoroutineScope,
    private val dao: MinimapDao,
    private val defaultDispatcher: CoroutineDispatcher,
) {
    private var simFogStore: SimFogStore? = null
    private var simWalkJob: Job? = null

    val isActive: Boolean
        get() = simWalkJob?.isActive == true

    fun stop() {
        simWalkJob?.cancel()
        simWalkJob = null
        simFogStore = null
    }

    fun snapshotCells(): List<VisitedCellEntity> =
        simFogStore?.cells?.toList().orEmpty()

    fun overlayDiscoveredPois(cityPois: List<PoiEntity>): List<PoiEntity> {
        val simDiscovered = simFogStore?.discoveredPoiIds
        if (simDiscovered.isNullOrEmpty()) return cityPois
        return cityPois.map { poi ->
            val simTs = simDiscovered[poi.id]
            if (simTs != null && !poi.discovered) {
                poi.copy(discovered = true, discoveredAt = simTs)
            } else {
                poi
            }
        }
    }

    fun start(
        readState: () -> MinimapUiState,
        onPositionStep: (lat: Double, lon: Double, bearingDegrees: Float?) -> Unit,
        onDiscoveryStep: (FogStepResult) -> Unit,
    ) {
        stop()
        val ephemeralStore = SimFogStore(dao)
        val ephemeralEngine = FogDiscoveryEngine(ephemeralStore)
        simFogStore = ephemeralStore

        simWalkJob = scope.launch {
            var angleRad = 0.0
            var simClockMs = System.currentTimeMillis()
            while (isActive && simFogStore === ephemeralStore) {
                val state = readState()
                val next = computeNextStep(
                    lat = state.lat,
                    lon = state.lon,
                    routeBearing = state.nextStepBearingDegrees,
                    target = state.interestedPoi ?: state.nearestUndiscovered?.first,
                    orbitAngleRad = angleRad,
                )
                angleRad = next.nextOrbitAngleRad
                simClockMs += SIM_STEP_CLOCK_MS

                onPositionStep(next.lat, next.lon, next.bearingDegrees)

                val step = withContext(defaultDispatcher) {
                    ephemeralEngine.onPositionUpdate(next.lat, next.lon, simClockMs)
                }
                if (simFogStore !== ephemeralStore) break

                onDiscoveryStep(step)
                delay(SIM_TICK_DELAY_MS)
            }
        }
    }

    companion object {
        private const val SIM_STEP_METERS = 14.0
        private const val SIM_STEP_CLOCK_MS = 10_000L
        private const val SIM_TICK_DELAY_MS = 700L

        internal fun computeNextStep(
            lat: Double,
            lon: Double,
            routeBearing: Float?,
            target: PoiEntity?,
            orbitAngleRad: Double,
        ): SimWalkStepTarget {
            if (routeBearing != null || target != null) {
                val deg = routeBearing ?: MercatorMath.bearingDegrees(lat, lon, target!!.lat, target.lon)
                val bearingRad = Math.toRadians(deg.toDouble())
                // ~14 m per step (~2x walking speed visually, 10 s synthetic walk time -> 1.4 m/s)
                val stepDegLat = SIM_STEP_METERS / 111_320.0
                val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.1)
                return SimWalkStepTarget(
                    lat = lat + cos(bearingRad) * stepDegLat,
                    lon = lon + sin(bearingRad) * (stepDegLat / cosLat),
                    bearingDegrees = deg,
                    nextOrbitAngleRad = orbitAngleRad,
                )
            }
            val nextAngle = orbitAngleRad + 0.25
            return SimWalkStepTarget(
                lat = lat + cos(nextAngle) * 0.00010,
                lon = lon + sin(nextAngle) * 0.00014,
                bearingDegrees = null,
                nextOrbitAngleRad = nextAngle,
            )
        }
    }
}

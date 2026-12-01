package com.ntwey.minimap.location

import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.cos

/**
 * Shared fog-of-war tuning constants (used by the engine, ViewModel, and renderer).
 */
object FogConfig {
    /** Radius of the soft circle cleared around every visited fog cell / player position. */
    const val REVEAL_RADIUS_METERS = 80.0
}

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
 * - Fills the walking path between sparse GPS fixes (e.g. one fix per 30–60 s while the wrist is
 *   down) so the fog trail has no holes — but only at plausible walking speeds, so tram / car
 *   rides don't paint the map.
 * - Uncovers any undiscovered '?' POI once the walked path passes within [discoveryRadiusMeters].
 */
class FogDiscoveryEngine(
    private val store: FogStore,
    private val discoveryRadiusMeters: Double = DEFAULT_DISCOVERY_RADIUS_M,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxInterpolationSpeedMps: Double = MAX_WALKING_SPEED_MPS,
    private val maxInterpolationDistanceM: Double = MAX_INTERPOLATION_DISTANCE_M,
    private val maxInterpolationGapMs: Long = MAX_INTERPOLATION_GAP_MS,
) {
    private data class TrackPoint(val lat: Double, val lon: Double, val timestampMs: Long)

    private val mutex = Mutex()
    private val visitedPacked = HashSet<Long>()
    private var hydrated = false
    private var lastPoint: TrackPoint? = null

    suspend fun hydrateIfNeeded() {
        mutex.withLock {
            if (hydrated) return
            for (cell in store.loadAllVisitedCells()) {
                visitedPacked.add(MercatorMath.GridCell(cell.gx, cell.gy).pack())
            }
            hydrated = true
        }
    }

    /** Forget the previous fix (e.g. after tracking was paused) so no line is drawn across the gap. */
    suspend fun resetTrack() {
        mutex.withLock { lastPoint = null }
    }

    /** Clear all cached visited cells and track state after the user resets exploration progress. */
    suspend fun clearCache() {
        mutex.withLock {
            visitedPacked.clear()
            lastPoint = null
            hydrated = false
        }
    }

    suspend fun onPositionUpdate(
        lat: Double,
        lon: Double,
        timestampMs: Long = clockMs(),
    ): FogStepResult {
        hydrateIfNeeded()

        return mutex.withLock {
            val current = TrackPoint(lat, lon, timestampMs)
            val previous = lastPoint
            val segmentStart = previous?.takeIf { shouldInterpolate(it, current) }
            lastPoint = current

            // 1) Fog cells along the walked segment (or just the current position)
            val samples = if (segmentStart != null) {
                sampleSegment(segmentStart.lat, segmentStart.lon, lat, lon)
            } else {
                listOf(lat to lon)
            }
            val newCells = ArrayList<VisitedCellEntity>()
            for ((sLat, sLon) in samples) {
                val cell = MercatorMath.latLonToFogCell(sLat, sLon)
                if (visitedPacked.add(cell.pack())) {
                    newCells.add(VisitedCellEntity(cell.gx, cell.gy))
                }
            }
            if (newCells.isNotEmpty()) {
                store.saveVisitedCells(newCells)
            }

            // 2) '?' discovery: distance to the walked segment, not only to the latest fix
            val now = clockMs()
            val newlyDiscovered = mutableListOf<PoiEntity>()
            for (poi in store.getUndiscoveredPois()) {
                val dist = if (segmentStart != null) {
                    distanceToSegmentMeters(
                        poi.lat, poi.lon,
                        segmentStart.lat, segmentStart.lon,
                        lat, lon,
                    )
                } else {
                    MercatorMath.haversineMeters(lat, lon, poi.lat, poi.lon)
                }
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

    private fun shouldInterpolate(prev: TrackPoint, curr: TrackPoint): Boolean {
        val dist = MercatorMath.haversineMeters(prev.lat, prev.lon, curr.lat, curr.lon)
        if (dist < SAMPLE_STEP_M) return false // same spot, nothing to fill
        if (dist > maxInterpolationDistanceM) return false
        val dtMs = curr.timestampMs - prev.timestampMs
        if (dtMs <= 0L || dtMs > maxInterpolationGapMs) return false
        val speed = dist / (dtMs / 1000.0)
        return speed <= maxInterpolationSpeedMps
    }

    companion object {
        const val DEFAULT_DISCOVERY_RADIUS_M = 35.0

        /** Brisk walk / light jog. Faster movement (tram, bike, car) doesn't clear fog in between. */
        const val MAX_WALKING_SPEED_MPS = 3.2

        /** Never draw a straight line longer than this between two fixes. */
        const val MAX_INTERPOLATION_DISTANCE_M = 400.0

        /** Gaps longer than this (e.g. GPS paused while stationary) are not interpolated. */
        const val MAX_INTERPOLATION_GAP_MS = 5L * 60L * 1000L

        /** Sample spacing along a segment (fog cells are ~6.5 m at mid latitudes). */
        private const val SAMPLE_STEP_M = 4.0

        internal fun sampleSegment(
            lat1: Double,
            lon1: Double,
            lat2: Double,
            lon2: Double,
        ): List<Pair<Double, Double>> {
            val dist = MercatorMath.haversineMeters(lat1, lon1, lat2, lon2)
            val steps = ceil(dist / SAMPLE_STEP_M).toInt().coerceAtLeast(1)
            return (0..steps).map { i ->
                val t = i.toDouble() / steps
                (lat1 + (lat2 - lat1) * t) to (lon1 + (lon2 - lon1) * t)
            }
        }

        /** Distance from point P to segment AB using a local equirectangular projection (accurate < 1 km). */
        internal fun distanceToSegmentMeters(
            pLat: Double,
            pLon: Double,
            aLat: Double,
            aLon: Double,
            bLat: Double,
            bLon: Double,
        ): Double {
            val mPerDegLat = 111_320.0
            val mPerDegLon = 111_320.0 * cos(Math.toRadians(pLat))
            val ax = (aLon - pLon) * mPerDegLon
            val ay = (aLat - pLat) * mPerDegLat
            val bx = (bLon - pLon) * mPerDegLon
            val by = (bLat - pLat) * mPerDegLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq == 0.0) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + dx * t
            val cy = ay + dy * t
            return kotlin.math.sqrt(cx * cx + cy * cy)
        }
    }
}

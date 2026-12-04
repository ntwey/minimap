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
    suspend fun loadVisitedCellsInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): List<VisitedCellEntity>
    suspend fun saveVisitedCells(cells: List<VisitedCellEntity>)
    suspend fun getUndiscoveredPois(): List<PoiEntity>
    suspend fun markPoiDiscovered(poiId: String, timestamp: Long)
}

class RoomFogStore(private val dao: MinimapDao) : FogStore {
    override suspend fun loadVisitedCellsInBox(
        minGx: Int,
        maxGx: Int,
        minGy: Int,
        maxGy: Int,
    ): List<VisitedCellEntity> = dao.getVisitedCellsInBox(minGx, maxGx, minGy, maxGy)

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
 * Fixed-capacity open-addressed primitive `Long` set (~256 KB flat array, zero boxed `Long` objects).
 */
internal class PrimitiveLongSet(capacityPowerOfTwo: Int = DEFAULT_TABLE_CAPACITY) {
    init {
        require(capacityPowerOfTwo > 0 && (capacityPowerOfTwo and (capacityPowerOfTwo - 1)) == 0)
    }

    private val table = LongArray(capacityPowerOfTwo)
    private val mask = capacityPowerOfTwo - 1
    private var containsZero = false
    var size: Int = 0
        private set

    fun add(key: Long): Boolean {
        if (key == 0L) {
            if (containsZero) return false
            containsZero = true
            size++
            return true
        }
        var idx = mix64(key) and mask
        while (true) {
            val existing = table[idx]
            if (existing == 0L) {
                table[idx] = key
                size++
                return true
            }
            if (existing == key) return false
            idx = (idx + 1) and mask
        }
    }

    fun clear() {
        table.fill(0L)
        containsZero = false
        size = 0
    }

    companion object {
        const val DEFAULT_TABLE_CAPACITY = 32_768 // 256 KB flat primitive LongArray

        private fun mix64(k: Long): Int {
            val h = (k xor (k ushr 32)) * -0x61c8864680b583ebL
            return (h xor (h ushr 32)).toInt()
        }
    }
}

/**
 * Core fog-of-war & Witcher '?' discovery logic.
 * - Deduplicates visited grid cells inside a bounded local spatial window (~6.6 km × 6.6 km) using
 *   an unboxed [PrimitiveLongSet] so RAM stays flat (~256 KB) regardless of multi-city history (fixes B4).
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
    private val cacheHalfWindowCells: Int = DEFAULT_CACHE_HALF_WINDOW_CELLS,
) {
    private data class TrackPoint(val lat: Double, val lon: Double, val timestampMs: Long)

    private val mutex = Mutex()
    private val visitedPacked = PrimitiveLongSet()
    private var windowLoaded = false
    private var windowMinGx = 0
    private var windowMaxGx = 0
    private var windowMinGy = 0
    private var windowMaxGy = 0
    private var lastPoint: TrackPoint? = null

    /** Forget the previous fix (e.g. after tracking was paused) so no line is drawn across the gap. */
    suspend fun resetTrack() {
        mutex.withLock { lastPoint = null }
    }

    /** Clear all cached visited cells and track state after the user resets exploration progress. */
    suspend fun clearCache() {
        mutex.withLock {
            visitedPacked.clear()
            windowLoaded = false
            lastPoint = null
        }
    }

    internal suspend fun cachedCellCountForTest(): Int = mutex.withLock { visitedPacked.size }

    private suspend fun ensureWindowLocked(centerGx: Int, centerGy: Int) {
        val margin = (cacheHalfWindowCells / 4).coerceAtLeast(16)
        val insideSafeMargin = windowLoaded &&
            visitedPacked.size < MAX_CACHED_CELLS &&
            centerGx in (windowMinGx + margin)..(windowMaxGx - margin) &&
            centerGy in (windowMinGy + margin)..(windowMaxGy - margin)
        if (insideSafeMargin) return

        val minGx = (centerGx - cacheHalfWindowCells).coerceAtLeast(0)
        val maxGx = (centerGx + cacheHalfWindowCells).coerceAtMost(MercatorMath.FOG_GRID_SIZE - 1)
        val minGy = (centerGy - cacheHalfWindowCells).coerceAtLeast(0)
        val maxGy = (centerGy + cacheHalfWindowCells).coerceAtMost(MercatorMath.FOG_GRID_SIZE - 1)

        visitedPacked.clear()
        for (cell in store.loadVisitedCellsInBox(minGx, maxGx, minGy, maxGy)) {
            if (visitedPacked.size >= MAX_CACHED_CELLS) break
            visitedPacked.add(MercatorMath.GridCell(cell.gx, cell.gy).pack())
        }
        windowMinGx = minGx
        windowMaxGx = maxGx
        windowMinGy = minGy
        windowMaxGy = maxGy
        windowLoaded = true
    }

    suspend fun onPositionUpdate(
        lat: Double,
        lon: Double,
        timestampMs: Long = clockMs(),
    ): FogStepResult {
        return mutex.withLock {
            val centerCell = MercatorMath.latLonToFogCell(lat, lon)
            ensureWindowLocked(centerCell.gx, centerCell.gy)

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
                if (visitedPacked.size >= MAX_CACHED_CELLS) {
                    ensureWindowLocked(centerCell.gx, centerCell.gy)
                }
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

        /** ~512 fog cells (~3.3 km radius = ~6.6 km × 6.6 km local deduplication window). */
        const val DEFAULT_CACHE_HALF_WINDOW_CELLS = 512

        /** Upper bound on in-memory cached entries (~50% load factor of 32,768-slot PrimitiveLongSet). */
        internal const val MAX_CACHED_CELLS = 16_384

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
            val mPerDegLon = 111_320.0 * cos(Math.toRadians(pLat)).coerceAtLeast(0.01)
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

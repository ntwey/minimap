package com.ntwey.minimap.location

import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.abs

enum class TurnDirection(val symbol: String) {
    LEFT("↰"),
    RIGHT("↱"),
    UTURN("↺"),
    ARRIVED("✓"),
}

data class TurnCue(
    val direction: TurnDirection,
    val distanceMeters: Double,
    val vertexLat: Double,
    val vertexLon: Double,
)

/**
 * Pure-Kotlin turn-by-turn maneuver detector (F2) for offline walking routes.
 * Inspects upcoming polyline vertices along [WalkRoute] to identify Left / Right / U-turn / Arrived
 * cues so the walker can navigate wrist-down via distinct haptic patterns.
 */
object TurnNavigationEngine {

    const val TURN_ANGLE_THRESHOLD_DEG = 35f
    const val UTURN_ANGLE_THRESHOLD_DEG = 135f
    const val ARRIVAL_THRESHOLD_M = 25.0
    const val HAPTIC_TRIGGER_DISTANCE_M = 28.0
    const val DEFAULT_LOOKAHEAD_M = 80.0

    fun detectUpcomingTurn(
        route: WalkRoute?,
        lookaheadMeters: Double = DEFAULT_LOOKAHEAD_M,
    ): TurnCue? {
        if (route == null || route.points.size < 2) return null

        val goal = route.points.last()
        if (route.totalDistanceMeters <= ARRIVAL_THRESHOLD_M) {
            return TurnCue(
                direction = TurnDirection.ARRIVED,
                distanceMeters = route.totalDistanceMeters,
                vertexLat = goal.lat,
                vertexLon = goal.lon,
            )
        }

        if (!route.isStreetRouted || route.points.size < 3) return null

        val pts = route.points
        var distFromStart = 0.0
        for (i in 1 until pts.size - 1) {
            val prev = pts[i - 1]
            val curr = pts[i]
            val next = pts[i + 1]

            val inDist = MercatorMath.haversineMeters(prev.lat, prev.lon, curr.lat, curr.lon)
            distFromStart += inDist
            if (distFromStart > lookaheadMeters) break

            val outDist = MercatorMath.haversineMeters(curr.lat, curr.lon, next.lat, next.lon)
            // Ignore tiny 1-2 m micro-jogs that aren't real street turns
            if (inDist < 3.0 || outDist < 3.0) continue

            val bIn = MercatorMath.bearingDegrees(prev.lat, prev.lon, curr.lat, curr.lon)
            val bOut = MercatorMath.bearingDegrees(curr.lat, curr.lon, next.lat, next.lon)
            val delta = signedAngleDeltaDegrees(bIn, bOut)

            val direction = when {
                abs(delta) >= UTURN_ANGLE_THRESHOLD_DEG -> TurnDirection.UTURN
                delta >= TURN_ANGLE_THRESHOLD_DEG -> TurnDirection.RIGHT
                delta <= -TURN_ANGLE_THRESHOLD_DEG -> TurnDirection.LEFT
                else -> null
            }
            if (direction != null) {
                return TurnCue(
                    direction = direction,
                    distanceMeters = distFromStart,
                    vertexLat = curr.lat,
                    vertexLon = curr.lon,
                )
            }
        }
        return null
    }

    /** Signed turn angle in `[-180, +180)`: positive = right/clockwise, negative = left/CCW. */
    fun signedAngleDeltaDegrees(fromDeg: Float, toDeg: Float): Float {
        return ((toDeg - fromDeg + 540f) % 360f) - 180f
    }
}

/**
 * Deduplicates turn-by-turn haptic triggers so each intersection fires once when the walker enters
 * the trigger zone (~28 m before the turn), rather than vibrating on every GPS fix.
 */
class TurnHapticDeduplicator {
    private var lastDirection: TurnDirection? = null
    private var lastLat: Double = Double.NaN
    private var lastLon: Double = Double.NaN

    fun reset() {
        lastDirection = null
        lastLat = Double.NaN
        lastLon = Double.NaN
    }

    /** Returns `true` if a haptic pulse should fire right now for [cue]. */
    fun shouldAlert(cue: TurnCue?): Boolean {
        if (cue == null) return false
        if (cue.direction != TurnDirection.ARRIVED &&
            cue.distanceMeters > TurnNavigationEngine.HAPTIC_TRIGGER_DISTANCE_M
        ) {
            return false
        }
        val alreadyAlertedSameVertex = lastDirection == cue.direction &&
            !lastLat.isNaN() &&
            MercatorMath.haversineMeters(lastLat, lastLon, cue.vertexLat, cue.vertexLon) < 12.0
        if (alreadyAlertedSameVertex) return false

        lastDirection = cue.direction
        lastLat = cue.vertexLat
        lastLon = cue.vertexLon
        return true
    }
}

/**
 * Pure-Kotlin "Witcher Senses" proximity sonar policy (F3).
 * Within 150 m of an undiscovered `?`, computes normalized warmth (`0..1`) and fires faster gentle
 * haptic heartbeats as the walker gets closer (10 s -> 6 s -> 3 s).
 */
class ProximitySonarEngine(
    private val maxRangeMeters: Double = DEFAULT_MAX_RANGE_M,
    private val minRangeMeters: Double = FogDiscoveryEngine.DEFAULT_DISCOVERY_RADIUS_M,
) {
    private var lastPulseElapsedMs: Long = Long.MIN_VALUE

    fun reset() {
        lastPulseElapsedMs = Long.MIN_VALUE
    }

    /** Returns normalized proximity warmth in `0f..1f` (`0f` when outside [maxRangeMeters]). */
    fun intensityForDistance(distanceMeters: Double?): Float {
        if (distanceMeters == null || distanceMeters > maxRangeMeters) return 0f
        if (distanceMeters <= minRangeMeters) return 1f
        val span = (maxRangeMeters - minRangeMeters).coerceAtLeast(1.0)
        return (1.0 - ((distanceMeters - minRangeMeters) / span)).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Evaluates whether a Witcher Senses sonar pulse should fire at [nowElapsedMs].
     * Returns the pulse intensity (`0f..1f`) if a pulse should trigger, or `null` otherwise.
     */
    fun pollPulseIntensity(distanceMeters: Double?, nowElapsedMs: Long): Float? {
        if (distanceMeters == null || distanceMeters > maxRangeMeters || distanceMeters <= minRangeMeters) {
            return null
        }
        val intervalMs = when {
            distanceMeters <= 65.0 -> 3_000L
            distanceMeters <= 100.0 -> 6_000L
            else -> 10_000L
        }
        if (lastPulseElapsedMs != Long.MIN_VALUE && (nowElapsedMs - lastPulseElapsedMs) < intervalMs) {
            return null
        }
        lastPulseElapsedMs = nowElapsedMs
        return intensityForDistance(distanceMeters)
    }

    companion object {
        const val DEFAULT_MAX_RANGE_M = 150.0
    }
}

package com.ntwey.minimap.location

/**
 * GPS polling cadence for a given [TrackingMode].
 */
data class GpsRequestSpec(
    val intervalMs: Long,
    val minIntervalMs: Long,
    val maxDelayMs: Long,
    val minDistanceM: Float,
)

/**
 * Watchdog action computed by [TrackingModePolicy.evaluateStillness].
 */
enum class StillnessAction {
    NONE,
    PAUSE_GPS_ARM_MOTION,
    AUTO_STOP,
}

/**
 * Pure-Kotlin state machine governing adaptive GPS power modes in [LocationTrackingService] (T2):
 * - [TrackingMode.LIVE]: screen interactive -> 4 s fixes.
 * - [TrackingMode.BACKGROUND]: wrist down / app backgrounded -> batched 45–60 s fixes.
 * - [TrackingMode.PAUSED_STILL]: stationary >= 3 min in background -> GPS off until significant motion.
 * - [StillnessAction.AUTO_STOP]: stationary >= 20 min in background -> stop service automatically.
 */
object TrackingModePolicy {
    // LIVE: minimap on screen
    const val LIVE_INTERVAL_MS = 4_000L
    const val LIVE_MIN_INTERVAL_MS = 2_000L
    const val LIVE_MIN_DISTANCE_M = 5f

    // BACKGROUND: wrist down / ambient / app closed while walking (batched every 45–60 s)
    const val BACKGROUND_INTERVAL_MS = 45_000L
    const val BACKGROUND_MIN_INTERVAL_MS = 30_000L
    const val BACKGROUND_MAX_UPDATE_DELAY_MS = 60_000L
    const val BACKGROUND_MIN_DISTANCE_M = 15f

    // Stillness & battery protection thresholds
    const val STILL_RADIUS_M = 25.0
    const val STILL_TIMEOUT_MS = 3L * 60L * 1000L
    const val AUTO_STOP_TIMEOUT_MS = 20L * 60L * 1000L
    const val WATCHDOG_INTERVAL_MS = 30_000L

    fun resolveTargetMode(
        uiVisible: Boolean,
        currentMode: TrackingMode,
        forceResume: Boolean = false,
    ): TrackingMode = when {
        uiVisible -> TrackingMode.LIVE
        currentMode == TrackingMode.PAUSED_STILL && !forceResume -> TrackingMode.PAUSED_STILL
        else -> TrackingMode.BACKGROUND
    }

    fun requestSpecFor(mode: TrackingMode): GpsRequestSpec? = when (mode) {
        TrackingMode.LIVE -> GpsRequestSpec(
            intervalMs = LIVE_INTERVAL_MS,
            minIntervalMs = LIVE_MIN_INTERVAL_MS,
            maxDelayMs = 0L,
            minDistanceM = LIVE_MIN_DISTANCE_M,
        )
        TrackingMode.BACKGROUND -> GpsRequestSpec(
            intervalMs = BACKGROUND_INTERVAL_MS,
            minIntervalMs = BACKGROUND_MIN_INTERVAL_MS,
            maxDelayMs = BACKGROUND_MAX_UPDATE_DELAY_MS,
            minDistanceM = BACKGROUND_MIN_DISTANCE_M,
        )
        TrackingMode.OFF, TrackingMode.PAUSED_STILL -> null
    }

    fun evaluateStillness(
        uiVisible: Boolean,
        currentMode: TrackingMode,
        stillDurationMs: Long,
        hasSignificantMotionSensor: Boolean,
    ): StillnessAction {
        if (uiVisible) return StillnessAction.NONE
        if (stillDurationMs >= AUTO_STOP_TIMEOUT_MS) return StillnessAction.AUTO_STOP
        if (currentMode == TrackingMode.BACKGROUND &&
            stillDurationMs >= STILL_TIMEOUT_MS &&
            hasSignificantMotionSensor
        ) {
            return StillnessAction.PAUSE_GPS_ARM_MOTION
        }
        return StillnessAction.NONE
    }
}

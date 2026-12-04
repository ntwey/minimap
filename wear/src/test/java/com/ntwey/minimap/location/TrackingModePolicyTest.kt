package com.ntwey.minimap.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TrackingModePolicyTest {

    @Test
    fun resolveTargetMode_prioritizesLiveWhenUiVisible() {
        assertEquals(
            TrackingMode.LIVE,
            TrackingModePolicy.resolveTargetMode(
                uiVisible = true,
                currentMode = TrackingMode.PAUSED_STILL,
            ),
        )
        assertEquals(
            TrackingMode.LIVE,
            TrackingModePolicy.resolveTargetMode(
                uiVisible = true,
                currentMode = TrackingMode.BACKGROUND,
            ),
        )
    }

    @Test
    fun resolveTargetMode_preservesPausedStillUntilForcedResume() {
        assertEquals(
            TrackingMode.PAUSED_STILL,
            TrackingModePolicy.resolveTargetMode(
                uiVisible = false,
                currentMode = TrackingMode.PAUSED_STILL,
                forceResume = false,
            ),
        )
        assertEquals(
            TrackingMode.BACKGROUND,
            TrackingModePolicy.resolveTargetMode(
                uiVisible = false,
                currentMode = TrackingMode.PAUSED_STILL,
                forceResume = true,
            ),
        )
    }

    @Test
    fun evaluateStillness_transitionsFromNoneToPauseToAutoStop() {
        // Screen visible -> never pause or auto-stop
        assertEquals(
            StillnessAction.NONE,
            TrackingModePolicy.evaluateStillness(
                uiVisible = true,
                currentMode = TrackingMode.LIVE,
                stillDurationMs = TrackingModePolicy.AUTO_STOP_TIMEOUT_MS + 10_000L,
                hasSignificantMotionSensor = true,
            ),
        )

        // Under 3 min in background -> keep running
        assertEquals(
            StillnessAction.NONE,
            TrackingModePolicy.evaluateStillness(
                uiVisible = false,
                currentMode = TrackingMode.BACKGROUND,
                stillDurationMs = TrackingModePolicy.STILL_TIMEOUT_MS - 1L,
                hasSignificantMotionSensor = true,
            ),
        )

        // >= 3 min in background with motion sensor -> pause GPS
        assertEquals(
            StillnessAction.PAUSE_GPS_ARM_MOTION,
            TrackingModePolicy.evaluateStillness(
                uiVisible = false,
                currentMode = TrackingMode.BACKGROUND,
                stillDurationMs = TrackingModePolicy.STILL_TIMEOUT_MS,
                hasSignificantMotionSensor = true,
            ),
        )

        // No motion sensor -> stay in low-rate background instead of pausing
        assertEquals(
            StillnessAction.NONE,
            TrackingModePolicy.evaluateStillness(
                uiVisible = false,
                currentMode = TrackingMode.BACKGROUND,
                stillDurationMs = TrackingModePolicy.STILL_TIMEOUT_MS,
                hasSignificantMotionSensor = false,
            ),
        )

        // >= 20 min stationary (even from PAUSED_STILL) -> auto-stop
        assertEquals(
            StillnessAction.AUTO_STOP,
            TrackingModePolicy.evaluateStillness(
                uiVisible = false,
                currentMode = TrackingMode.PAUSED_STILL,
                stillDurationMs = TrackingModePolicy.AUTO_STOP_TIMEOUT_MS,
                hasSignificantMotionSensor = true,
            ),
        )
    }

    @Test
    fun requestSpecFor_returnsExpectedCadences() {
        val live = TrackingModePolicy.requestSpecFor(TrackingMode.LIVE)
        val bg = TrackingModePolicy.requestSpecFor(TrackingMode.BACKGROUND)
        assertNotNull(live)
        assertNotNull(bg)
        assertEquals(TrackingModePolicy.LIVE_INTERVAL_MS, live!!.intervalMs)
        assertEquals(0L, live.maxDelayMs)
        assertEquals(TrackingModePolicy.BACKGROUND_INTERVAL_MS, bg!!.intervalMs)
        assertEquals(TrackingModePolicy.BACKGROUND_MAX_UPDATE_DELAY_MS, bg.maxDelayMs)
        assertNull(TrackingModePolicy.requestSpecFor(TrackingMode.OFF))
        assertNull(TrackingModePolicy.requestSpecFor(TrackingMode.PAUSED_STILL))
    }
}

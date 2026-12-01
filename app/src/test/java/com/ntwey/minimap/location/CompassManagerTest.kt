package com.ntwey.minimap.location

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Test

class CompassManagerTest {

    @Test
    fun defaultCalibrationFixes90DegreeCrownOffset() {
        // When raw sensor reports +90° (pointing toward crown) while facing North,
        // normalized heading should point straight up (0° = North).
        assertEquals(0f, CompassManager.normalizeHeadingDegrees(90f), 0.01f)
        // Turning 90° clockwise to face East (raw 180°) -> 90° (East)
        assertEquals(90f, CompassManager.normalizeHeadingDegrees(180f), 0.01f)
        // Facing West (raw 0°) -> 270° (West)
        assertEquals(270f, CompassManager.normalizeHeadingDegrees(0f), 0.01f)
    }

    @Test
    fun handlesInvertedDisplayRotationForOppositeWrist() {
        // With crown-on-left (ROTATION_180), heading flips by 180° cleanly
        assertEquals(
            180f,
            CompassManager.normalizeHeadingDegrees(
                rawAzimuthDeg = 90f,
                displayRotation = Surface.ROTATION_180,
            ),
            0.01f,
        )
    }
}

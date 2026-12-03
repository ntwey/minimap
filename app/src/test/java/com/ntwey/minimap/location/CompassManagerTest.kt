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

    @Test
    fun appliesTrueNorthMagneticDeclination() {
        // Positive East declination (+3.0° in Switzerland) shifts heading clockwise cleanly
        assertEquals(
            3.0f,
            CompassManager.normalizeHeadingDegrees(
                rawAzimuthDeg = 90f,
                declinationDeg = 3.0f,
            ),
            0.01f,
        )
        // Negative West declination (-5.0°) wraps smoothly across 0°/360°
        assertEquals(
            355.0f,
            CompassManager.normalizeHeadingDegrees(
                rawAzimuthDeg = 90f,
                declinationDeg = -5.0f,
            ),
            0.01f,
        )
    }

    @Test
    fun supportsCustomHardwareCalibrationOffsetAndWrapAroundAngles() {
        // Watches without a 90° sensor-frame offset can pass calibrationOffsetDeg = 0f
        assertEquals(
            45f,
            CompassManager.normalizeHeadingDegrees(
                rawAzimuthDeg = 45f,
                calibrationOffsetDeg = 0f,
            ),
            0.01f,
        )
        // Shortest angular delta across 359° -> 1° wrap-around is 2°
        assertEquals(2f, CompassManager.angularDeltaDegrees(359f, 1f), 0.01f)
    }
}

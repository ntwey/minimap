package com.ntwey.minimap.health

import com.ntwey.minimap.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkWorkoutMetricsTest {

    @Test
    fun selectEnabledMetrics_respectsPermissionsAndHardwareCapabilities() {
        val allHardware = setOf(
            WorkoutMetricKind.STEPS_TOTAL,
            WorkoutMetricKind.DISTANCE_TOTAL,
            WorkoutMetricKind.CALORIES_TOTAL,
            WorkoutMetricKind.HEART_RATE_BPM,
        )

        val activityOnly = WorkoutMetricsPolicy.selectEnabledMetrics(
            hardwareSupported = allHardware,
            hasActivityRecognition = true,
            hasBodySensors = false,
        )
        assertEquals(
            setOf(
                WorkoutMetricKind.STEPS_TOTAL,
                WorkoutMetricKind.DISTANCE_TOTAL,
                WorkoutMetricKind.CALORIES_TOTAL,
            ),
            activityOnly,
        )

        val bodySensorsOnly = WorkoutMetricsPolicy.selectEnabledMetrics(
            hardwareSupported = allHardware,
            hasActivityRecognition = false,
            hasBodySensors = true,
        )
        assertEquals(setOf(WorkoutMetricKind.HEART_RATE_BPM), bodySensorsOnly)

        val limitedHardware = WorkoutMetricsPolicy.selectEnabledMetrics(
            hardwareSupported = setOf(WorkoutMetricKind.STEPS_TOTAL),
            hasActivityRecognition = true,
            hasBodySensors = true,
        )
        assertEquals(setOf(WorkoutMetricKind.STEPS_TOTAL), limitedHardware)
    }

    @Test
    fun formatDuration_handlesMinutesAndHours() {
        assertEquals("00:00", WorkoutMetricsFormatter.formatDuration(-5L))
        assertEquals("04:09", WorkoutMetricsFormatter.formatDuration(249L))
        assertEquals("1:05:12", WorkoutMetricsFormatter.formatDuration(3912L))
    }

    @Test
    fun formatSummaryLine_combinesAvailableMetricsInMetricAndImperial() {
        val metrics = WalkWorkoutMetrics(
            status = WorkoutStatus.ACTIVE,
            steps = 2450L,
            distanceMeters = 1850.0,
            caloriesKcal = 142.4,
            heartRateBpm = 112,
            activeDurationSeconds = 1230L,
        )
        assertTrue(metrics.isActive)
        assertEquals(
            "20:30 · 2,450 stp · 1.9 km · 142 kcal · ♥ 112 bpm",
            WorkoutMetricsFormatter.formatSummaryLine(metrics, useImperial = false),
        )
        assertEquals(
            "20:30 · 2,450 stp · 1.1 mi · 142 kcal · ♥ 112 bpm",
            WorkoutMetricsFormatter.formatSummaryLine(metrics, useImperial = true),
        )
    }

    @Test
    fun formatHeartRate_ignoresZeroAndNegative() {
        assertNull(WorkoutMetricsFormatter.formatHeartRate(null))
        assertNull(WorkoutMetricsFormatter.formatHeartRate(0))
        assertNull(WorkoutMetricsFormatter.formatHeartRate(-10))
        assertEquals("98 bpm", WorkoutMetricsFormatter.formatHeartRate(98))
    }

    @Test
    fun appSettings_workoutSyncDefaultsToOptInFalse() {
        assertFalse(AppSettings().workoutSyncEnabled)
    }
}

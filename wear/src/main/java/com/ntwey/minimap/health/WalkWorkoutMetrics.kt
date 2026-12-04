package com.ntwey.minimap.health

import com.ntwey.minimap.data.DistanceFormatter
import java.util.Locale
import kotlin.math.roundToInt

enum class WorkoutStatus {
    IDLE,
    STARTING,
    ACTIVE,
    UNAVAILABLE,
}

enum class WorkoutMetricKind {
    STEPS_TOTAL,
    DISTANCE_TOTAL,
    CALORIES_TOTAL,
    HEART_RATE_BPM,
}

data class WalkWorkoutMetrics(
    val status: WorkoutStatus = WorkoutStatus.IDLE,
    val steps: Long = 0L,
    val distanceMeters: Double = 0.0,
    val caloriesKcal: Double = 0.0,
    val heartRateBpm: Int? = null,
    val activeDurationSeconds: Long = 0L,
) {
    val isActive: Boolean
        get() = status == WorkoutStatus.ACTIVE || status == WorkoutStatus.STARTING
}

/**
 * Pure-Kotlin capability & permission selector for Wear OS Health Services walking workouts (F10).
 */
object WorkoutMetricsPolicy {
    fun selectEnabledMetrics(
        hardwareSupported: Set<WorkoutMetricKind>,
        hasActivityRecognition: Boolean,
        hasBodySensors: Boolean,
    ): Set<WorkoutMetricKind> {
        val result = linkedSetOf<WorkoutMetricKind>()
        if (hasActivityRecognition) {
            if (WorkoutMetricKind.STEPS_TOTAL in hardwareSupported) {
                result += WorkoutMetricKind.STEPS_TOTAL
            }
            if (WorkoutMetricKind.DISTANCE_TOTAL in hardwareSupported) {
                result += WorkoutMetricKind.DISTANCE_TOTAL
            }
            if (WorkoutMetricKind.CALORIES_TOTAL in hardwareSupported) {
                result += WorkoutMetricKind.CALORIES_TOTAL
            }
        }
        if (hasBodySensors && WorkoutMetricKind.HEART_RATE_BPM in hardwareSupported) {
            result += WorkoutMetricKind.HEART_RATE_BPM
        }
        return result
    }
}

/**
 * Formats [WalkWorkoutMetrics] for the Wear OS Codex card and compact status rows.
 */
object WorkoutMetricsFormatter {
    fun formatDuration(totalSeconds: Long): String {
        val safe = totalSeconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val seconds = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSteps(steps: Long): String =
        String.format(Locale.US, "%,d", steps.coerceAtLeast(0L))

    fun formatCalories(caloriesKcal: Double): String =
        "${caloriesKcal.coerceAtLeast(0.0).roundToInt()} kcal"

    fun formatHeartRate(bpm: Int?): String? =
        bpm?.takeIf { it > 0 }?.let { "$it bpm" }

    fun formatSummaryLine(metrics: WalkWorkoutMetrics, useImperial: Boolean): String {
        val parts = buildList {
            add(formatDuration(metrics.activeDurationSeconds))
            if (metrics.steps > 0L) add("${formatSteps(metrics.steps)} stp")
            if (metrics.distanceMeters >= 10.0) {
                add(DistanceFormatter.formatMeters(metrics.distanceMeters, useImperial))
            }
            if (metrics.caloriesKcal >= 1.0) add(formatCalories(metrics.caloriesKcal))
            formatHeartRate(metrics.heartRateBpm)?.let { add("♥ $it") }
        }
        return parts.joinToString(" · ")
    }
}

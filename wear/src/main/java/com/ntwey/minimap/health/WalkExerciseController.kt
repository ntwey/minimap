package com.ntwey.minimap.health

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseState
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseUpdate
import com.ntwey.minimap.location.TrackingStateBus
import kotlinx.coroutines.guava.await
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt

/**
 * Manages an optional Wear OS Health Services [ExerciseType.WALKING] workout session alongside
 * Minimap's adaptive GPS tracking (F10).
 *
 * Design notes:
 * - GPS is intentionally disabled inside [ExerciseConfig] (`isGpsEnabled = false`) because
 *   `LocationTrackingService` already runs Pixel Watch 3 adaptive GPS, avoiding double-drain.
 * - Degrades gracefully to [WorkoutStatus.UNAVAILABLE] if Health Services is absent (e.g. generic
 *   emulators) or required runtime permissions have not been granted.
 */
class WalkExerciseController(context: Context) {

    private val appContext = context.applicationContext
    private val exerciseClient by lazy {
        HealthServices.getClient(appContext).exerciseClient
    }

    @Volatile
    private var started = false

    @Volatile
    private var latestMetrics = WalkWorkoutMetrics()

    private val updateCallback = object : ExerciseUpdateCallback {
        override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
            val state = update.exerciseStateInfo.state
            val latest = update.latestMetrics

            val steps = latest.getData(DataType.STEPS_TOTAL)?.total ?: latestMetrics.steps
            val distance = latest.getData(DataType.DISTANCE_TOTAL)?.total ?: latestMetrics.distanceMeters
            val calories = latest.getData(DataType.CALORIES_TOTAL)?.total ?: latestMetrics.caloriesKcal
            val hr = latest.getData(DataType.HEART_RATE_BPM)
                .lastOrNull()
                ?.value
                ?.roundToInt()
                ?.takeIf { it > 0 }
                ?: latestMetrics.heartRateBpm

            val activeSeconds = update.activeDurationCheckpoint?.let { checkpoint ->
                val elapsedSinceCheckpoint = if (state == ExerciseState.ACTIVE) {
                    Duration.between(checkpoint.time, Instant.now()).coerceAtLeast(Duration.ZERO)
                } else {
                    Duration.ZERO
                }
                checkpoint.activeDuration.plus(elapsedSinceCheckpoint).seconds.coerceAtLeast(0L)
            } ?: latestMetrics.activeDurationSeconds

            val mappedStatus = when {
                state.isEnded -> WorkoutStatus.IDLE
                state == ExerciseState.ACTIVE || state.isPaused -> WorkoutStatus.ACTIVE
                else -> WorkoutStatus.STARTING
            }

            latestMetrics = WalkWorkoutMetrics(
                status = mappedStatus,
                steps = steps,
                distanceMeters = distance,
                caloriesKcal = calories,
                heartRateBpm = hr,
                activeDurationSeconds = activeSeconds,
            )
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)
        }

        override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {
            // Walking sightseeing sessions do not split laps.
        }

        override fun onRegistered() {
            Log.d(TAG, "ExerciseUpdateCallback registered")
        }

        override fun onRegistrationFailed(throwable: Throwable) {
            Log.w(TAG, "ExerciseUpdateCallback registration failed", throwable)
            latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.UNAVAILABLE)
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)
        }

        override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {
            // Handled passively via metric updates.
        }
    }

    suspend fun startIfSupported() {
        if (started) return

        val hasActivityRecognition = hasPermission(Manifest.permission.ACTIVITY_RECOGNITION)
        val hasBodySensors = hasPermission(Manifest.permission.BODY_SENSORS)
        if (!hasActivityRecognition && !hasBodySensors) {
            Log.i(TAG, "Skipping Health Services workout: no fitness permissions granted")
            latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.UNAVAILABLE)
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)
            return
        }

        try {
            val capabilities = exerciseClient.getCapabilitiesAsync().await()
            if (ExerciseType.WALKING !in capabilities.supportedExerciseTypes) {
                Log.i(TAG, "ExerciseType.WALKING not supported on this device")
                latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.UNAVAILABLE)
                TrackingStateBus.emitWorkoutMetrics(latestMetrics)
                return
            }

            val walkCaps = capabilities.getExerciseTypeCapabilities(ExerciseType.WALKING)
            val hardwareSupported = buildSet {
                if (DataType.STEPS_TOTAL in walkCaps.supportedDataTypes) add(WorkoutMetricKind.STEPS_TOTAL)
                if (DataType.DISTANCE_TOTAL in walkCaps.supportedDataTypes) add(WorkoutMetricKind.DISTANCE_TOTAL)
                if (DataType.CALORIES_TOTAL in walkCaps.supportedDataTypes) add(WorkoutMetricKind.CALORIES_TOTAL)
                if (DataType.HEART_RATE_BPM in walkCaps.supportedDataTypes) add(WorkoutMetricKind.HEART_RATE_BPM)
            }

            val enabledKinds = WorkoutMetricsPolicy.selectEnabledMetrics(
                hardwareSupported = hardwareSupported,
                hasActivityRecognition = hasActivityRecognition,
                hasBodySensors = hasBodySensors,
            )
            if (enabledKinds.isEmpty()) {
                latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.UNAVAILABLE)
                TrackingStateBus.emitWorkoutMetrics(latestMetrics)
                return
            }

            val dataTypes = buildSet<DataType<*, *>> {
                if (WorkoutMetricKind.STEPS_TOTAL in enabledKinds) add(DataType.STEPS_TOTAL)
                if (WorkoutMetricKind.DISTANCE_TOTAL in enabledKinds) add(DataType.DISTANCE_TOTAL)
                if (WorkoutMetricKind.CALORIES_TOTAL in enabledKinds) add(DataType.CALORIES_TOTAL)
                if (WorkoutMetricKind.HEART_RATE_BPM in enabledKinds) add(DataType.HEART_RATE_BPM)
            }

            latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.STARTING)
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)

            exerciseClient.setUpdateCallback(updateCallback)

            val config = ExerciseConfig.builder(ExerciseType.WALKING)
                .setDataTypes(dataTypes)
                .setIsAutoPauseAndResumeEnabled(walkCaps.supportsAutoPauseAndResume)
                .setIsGpsEnabled(false)
                .build()

            exerciseClient.startExerciseAsync(config).await()
            started = true
            latestMetrics = latestMetrics.copy(status = WorkoutStatus.ACTIVE)
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)
            Log.i(TAG, "Health Services WALKING workout started with dataTypes=$enabledKinds")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start Health Services workout", t)
            started = false
            latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.UNAVAILABLE)
            TrackingStateBus.emitWorkoutMetrics(latestMetrics)
        }
    }

    suspend fun stop() {
        val wasStarted = started
        started = false
        try {
            if (wasStarted) {
                exerciseClient.endExerciseAsync().await()
                Log.i(TAG, "Health Services WALKING workout ended")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to end Health Services workout cleanly", t)
        }
        try {
            exerciseClient.clearUpdateCallbackAsync(updateCallback).await()
        } catch (t: Throwable) {
            Log.d(TAG, "Failed to clear ExerciseUpdateCallback", t)
        }
        latestMetrics = WalkWorkoutMetrics(status = WorkoutStatus.IDLE)
        TrackingStateBus.emitWorkoutMetrics(latestMetrics)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "WalkExerciseController"
    }
}

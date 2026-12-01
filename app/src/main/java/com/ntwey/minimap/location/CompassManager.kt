package com.ntwey.minimap.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Low-power watch compass using [Sensor.TYPE_ROTATION_VECTOR] at [SensorManager.SENSOR_DELAY_UI].
 * Applies display orientation (e.g. crown left vs. right) plus the Pixel Watch 3's -90°
 * wrist-facing alignment so 0° always points straight up (12 o'clock) when facing North.
 */
class CompassManager(
    context: Context,
    private val calibrationOffsetDeg: Float = DEFAULT_CALIBRATION_OFFSET_DEG,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val rotationSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var smoothedAzimuth: Float? = null
    private var lastEmittedAzimuth: Float? = null

    private val _azimuthDegrees = MutableStateFlow(0f)
    val azimuthDegrees: StateFlow<Float> = _azimuthDegrees.asStateFlow()

    private var registered = false

    fun start() {
        if (registered || rotationSensor == null) return
        sensorManager?.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_UI)
        registered = true
    }

    fun stop() {
        if (!registered) return
        sensorManager?.unregisterListener(this)
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        val rawDeg = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        val displayRotation = displayManager
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.rotation ?: Surface.ROTATION_0

        val correctedDeg = normalizeHeadingDegrees(
            rawAzimuthDeg = rawDeg,
            displayRotation = displayRotation,
            calibrationOffsetDeg = calibrationOffsetDeg,
        )

        val prev = smoothedAzimuth
        val next = if (prev == null) {
            correctedDeg
        } else {
            // Shortest angular delta for smooth wrap-around across 0°/360°
            val delta = ((correctedDeg - prev + 540f) % 360f) - 180f
            (prev + delta * SMOOTHING_ALPHA + 360f) % 360f
        }
        smoothedAzimuth = next

        val lastEmitted = lastEmittedAzimuth
        if (lastEmitted == null || angularDeltaDegrees(lastEmitted, next) >= EMIT_DEADBAND_DEG) {
            lastEmittedAzimuth = next
            _azimuthDegrees.value = next
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val SMOOTHING_ALPHA = 0.22f
        private const val EMIT_DEADBAND_DEG = 1.0f

        internal fun angularDeltaDegrees(a: Float, b: Float): Float {
            val diff = ((b - a + 540f) % 360f) - 180f
            return kotlin.math.abs(diff)
        }

        /**
         * Compensates for the +90° clockwise crown alignment on Pixel Watch 3 so the player
         * arrow points toward 12 o'clock (North) instead of 3 o'clock (crown) when facing North.
         */
        const val DEFAULT_CALIBRATION_OFFSET_DEG = -90f

        fun normalizeHeadingDegrees(
            rawAzimuthDeg: Float,
            displayRotation: Int = Surface.ROTATION_0,
            calibrationOffsetDeg: Float = DEFAULT_CALIBRATION_OFFSET_DEG,
        ): Float {
            val displayDeg = when (displayRotation) {
                Surface.ROTATION_90 -> 90f
                Surface.ROTATION_180 -> 180f
                Surface.ROTATION_270 -> 270f
                else -> 0f
            }
            return ((rawAzimuthDeg + displayDeg + calibrationOffsetDeg) % 360f + 360f) % 360f
        }
    }
}

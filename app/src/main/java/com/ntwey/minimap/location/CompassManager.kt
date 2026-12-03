package com.ntwey.minimap.location

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Low-power watch compass using [Sensor.TYPE_ROTATION_VECTOR] at [SensorManager.SENSOR_DELAY_UI].
 * - Caches display rotation via [DisplayManager.DisplayListener] instead of querying Binder IPC on
 *   every sensor event (fixes P12), and supports configurable [calibrationOffsetDeg].
 * - Applies True North magnetic declination via [GeomagneticField].
 * - Remaps the rotation matrix when the watch is tilted steeply (>60° pitch) to avoid gimbal lock.
 * - Reports low sensor accuracy via [needsCalibration] so the UI can show a figure-8 hint.
 */
class CompassManager(
    context: Context,
    calibrationOffsetDeg: Float = DEFAULT_CALIBRATION_OFFSET_DEG,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val rotationSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var smoothedAzimuth: Float? = null
    private var lastEmittedAzimuth: Float? = null

    @Volatile
    private var declinationDeg: Float = 0f

    @Volatile
    var calibrationOffsetDeg: Float = calibrationOffsetDeg

    @Volatile
    private var cachedDisplayRotation: Int = readDefaultDisplayRotation()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                cachedDisplayRotation = readDefaultDisplayRotation()
            }
        }
    }

    private val _azimuthDegrees = MutableStateFlow(0f)
    val azimuthDegrees: StateFlow<Float> = _azimuthDegrees.asStateFlow()

    private val _needsCalibration = MutableStateFlow(false)
    val needsCalibration: StateFlow<Boolean> = _needsCalibration.asStateFlow()

    private var registered = false

    fun start() {
        if (registered || rotationSensor == null) return
        cachedDisplayRotation = readDefaultDisplayRotation()
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        sensorManager?.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_UI)
        registered = true
    }

    fun stop() {
        if (!registered) return
        displayManager?.unregisterDisplayListener(displayListener)
        sensorManager?.unregisterListener(this)
        registered = false
    }

    private fun readDefaultDisplayRotation(): Int {
        return displayManager
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.rotation ?: Surface.ROTATION_0
    }

    /**
     * Update magnetic declination so reported headings align with True North rather than
     * Magnetic North (~2–3° East in Central Europe).
     */
    fun updateLocation(lat: Double, lon: Double, altitudeMeters: Float = 0f) {
        val field = GeomagneticField(
            lat.toFloat(),
            lon.toFloat(),
            altitudeMeters,
            System.currentTimeMillis(),
        )
        declinationDeg = field.declination
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        // When the wrist is held nearly vertical (>60° pitch), remap axes to avoid gimbal-lock flips
        val pitchDeg = abs(Math.toDegrees(orientationAngles[1].toDouble()))
        val rawDeg = if (pitchDeg > STEEP_PITCH_THRESHOLD_DEG) {
            SensorManager.remapCoordinateSystem(
                rotationMatrix,
                SensorManager.AXIS_X,
                SensorManager.AXIS_Z,
                remappedMatrix,
            )
            SensorManager.getOrientation(remappedMatrix, orientationAngles)
            Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        } else {
            Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        }

        val correctedDeg = normalizeHeadingDegrees(
            rawAzimuthDeg = rawDeg,
            displayRotation = cachedDisplayRotation,
            calibrationOffsetDeg = calibrationOffsetDeg,
            declinationDeg = declinationDeg,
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

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            _needsCalibration.value = accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
        }
    }

    companion object {
        private const val SMOOTHING_ALPHA = 0.22f
        private const val EMIT_DEADBAND_DEG = 1.0f
        private const val STEEP_PITCH_THRESHOLD_DEG = 60.0

        internal fun angularDeltaDegrees(a: Float, b: Float): Float {
            val diff = ((b - a + 540f) % 360f) - 180f
            return abs(diff)
        }

        /**
         * Default wrist-facing crown alignment offset for Pixel Watch 3 (crown at 3 o'clock).
         * Configurable via [CompassManager.calibrationOffsetDeg] for other watch hardware.
         */
        const val DEFAULT_CALIBRATION_OFFSET_DEG = -90f

        fun normalizeHeadingDegrees(
            rawAzimuthDeg: Float,
            displayRotation: Int = Surface.ROTATION_0,
            calibrationOffsetDeg: Float = DEFAULT_CALIBRATION_OFFSET_DEG,
            declinationDeg: Float = 0f,
        ): Float {
            val displayDeg = when (displayRotation) {
                Surface.ROTATION_90 -> 90f
                Surface.ROTATION_180 -> 180f
                Surface.ROTATION_270 -> 270f
                else -> 0f
            }
            return ((rawAzimuthDeg + displayDeg + calibrationOffsetDeg + declinationDeg) % 360f + 360f) % 360f
        }
    }
}

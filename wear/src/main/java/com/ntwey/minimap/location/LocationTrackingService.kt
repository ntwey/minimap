package com.ntwey.minimap.location

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.ntwey.minimap.BuildConfig
import com.ntwey.minimap.MainActivity
import com.ntwey.minimap.R
import com.ntwey.minimap.data.SharedPrefsSettingsStore
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.health.WalkExerciseController
import com.ntwey.minimap.health.WalkWorkoutMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class GeoFix(
    val lat: Double,
    val lon: Double,
    val accuracyMeters: Float,
    val timestampMs: Long,
)

/**
 * Adaptive GPS power modes (see [LocationTrackingService]).
 */
enum class TrackingMode {
    /** Tracking service not running. */
    OFF,

    /** Minimap visible on screen: fast fixes for a live arrow & route. */
    LIVE,

    /** Wrist down / app in background while walking: one fix about every 30 s. */
    BACKGROUND,

    /** Standing still: GPS fully off until the motion sensor detects walking again. */
    PAUSED_STILL,
}

/**
 * Process-wide reactive bus connecting [LocationTrackingService] to the Wear OS UI.
 */
object TrackingStateBus {
    private val _latestFix = MutableStateFlow<GeoFix?>(null)
    val latestFix: StateFlow<GeoFix?> = _latestFix.asStateFlow()

    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()

    private val _mode = MutableStateFlow(TrackingMode.OFF)
    val mode: StateFlow<TrackingMode> = _mode.asStateFlow()

    private val _uiVisible = MutableStateFlow(false)
    val uiVisible: StateFlow<Boolean> = _uiVisible.asStateFlow()

    private val _discoveries = MutableSharedFlow<PoiEntity>(extraBufferCapacity = 8)
    val discoveries: SharedFlow<PoiEntity> = _discoveries.asSharedFlow()

    private val _progressReset = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val progressReset: SharedFlow<Unit> = _progressReset.asSharedFlow()

    private val _cityPackSynced = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val cityPackSynced: SharedFlow<Unit> = _cityPackSynced.asSharedFlow()

    private val _workoutMetrics = MutableStateFlow(WalkWorkoutMetrics())
    val workoutMetrics: StateFlow<WalkWorkoutMetrics> = _workoutMetrics.asStateFlow()

    internal fun emitFix(fix: GeoFix) {
        _latestFix.value = fix
    }

    internal fun setMode(mode: TrackingMode) {
        _mode.value = mode
        _isTracking.value = mode != TrackingMode.OFF
    }

    /** Called by the Activity: true while the interactive (non-ambient) minimap is on screen. */
    fun setUiVisible(visible: Boolean) {
        _uiVisible.value = visible
    }

    internal fun emitDiscovery(poi: PoiEntity) {
        _discoveries.tryEmit(poi)
    }

    fun emitProgressReset() {
        _progressReset.tryEmit(Unit)
    }

    fun emitCityPackSynced() {
        _cityPackSynced.tryEmit(Unit)
    }

    internal fun emitWorkoutMetrics(metrics: WalkWorkoutMetrics) {
        _workoutMetrics.value = metrics
    }
}

/**
 * Battery-adaptive foreground location service for the Pixel Watch 3:
 * - [TrackingMode.LIVE]: app on screen -> high-accuracy fix every ~4 s.
 * - [TrackingMode.BACKGROUND]: wrist down / ambient / app closed -> one fix about every 30 s.
 *   [FogDiscoveryEngine] fills the walked path between fixes so the fog trail has no holes.
 * - [TrackingMode.PAUSED_STILL]: no movement for 3 min -> GPS off; the low-power significant-motion
 *   sensor wakes tracking up again as soon as you start walking.
 * - Tap "Stop" on the ongoing notification to end tracking completely.
 */
class LocationTrackingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var fogEngine: FogDiscoveryEngine
    private lateinit var fixBatchQueue: SequentialFixBatchQueue
    private lateinit var walkExerciseController: WalkExerciseController

    private var sensorManager: SensorManager? = null
    private var significantMotionSensor: Sensor? = null

    private var running = false
    private var currentMode = TrackingMode.OFF
    private var observerJob: Job? = null
    private var watchdogJob: Job? = null
    private var workoutJob: Job? = null

    // Stillness detection (all accessed on the main thread)
    private var anchorLat: Double? = null
    private var anchorLon: Double? = null
    private var lastMovementElapsedMs = 0L

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            // Process every fix (batched deliveries may contain several) in chronological order.
            // Reject missing-accuracy or mock locations in release builds (S6) and use monotonic
            // elapsedRealtimeNanos so wall-clock NTP jumps never break walking-speed math (B15).
            val validFixes = result.locations
                .asSequence()
                .filter { loc ->
                    loc.hasAccuracy() &&
                        loc.accuracy <= MAX_ACCEPTED_ACCURACY_M &&
                        (BuildConfig.DEBUG || !loc.isMock)
                }
                .map { loc ->
                    GeoFix(
                        lat = loc.latitude,
                        lon = loc.longitude,
                        accuracyMeters = loc.accuracy,
                        timestampMs = loc.elapsedRealtimeNanos / 1_000_000L,
                    )
                }
                .sortedBy { it.timestampMs }
                .toList()

            if (validFixes.isEmpty()) return

            for (fix in validFixes) {
                TrackingStateBus.emitFix(fix)
                noteMovement(fix)
            }

            // Enqueue onto a single FIFO consumer so batches never overtake each other on IO threads
            fixBatchQueue.enqueue(validFixes)
        }
    }

    private val motionTrigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            // One-shot sensor: walking detected again -> resume GPS
            Log.d(TAG, "Significant motion detected, resuming GPS")
            lastMovementElapsedMs = SystemClock.elapsedRealtime()
            anchorLat = null
            anchorLon = null
            applyMode(forceRequest = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        walkExerciseController = WalkExerciseController(this)
        val dao = AppDatabase.getInstance(this).minimapDao()
        fogEngine = FogDiscoveryEngine(RoomFogStore(dao))
        fixBatchQueue = SequentialFixBatchQueue(serviceScope) { fix ->
            val step = fogEngine.onPositionUpdate(fix.lat, fix.lon, fix.timestampMs)
            if (step.newlyDiscoveredPois.isNotEmpty()) {
                triggerDiscoveryHaptic()
                step.newlyDiscoveredPois.forEach { TrackingStateBus.emitDiscovery(it) }
            }
        }
        sensorManager = getSystemService(SensorManager::class.java)
        significantMotionSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        serviceScope.launch {
            TrackingStateBus.progressReset.collect {
                fogEngine.clearCache()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            TrackingPreferences.setEnabledByUser(this, false)
            shutdown()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SYNC_WORKOUT) {
            if (running) {
                syncWorkoutState()
            } else {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (!hasLocationPermission()) {
            shutdown()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val initialMode = if (TrackingStateBus.uiVisible.value) {
            TrackingMode.LIVE
        } else {
            TrackingMode.BACKGROUND
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildOngoingNotification(initialMode),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } catch (err: Exception) {
            // Android 14+ refuses location FGS starts from the background; just bail out cleanly
            Log.w(TAG, "Unable to start location foreground service", err)
            shutdown()
            return START_NOT_STICKY
        }

        if (!running) {
            running = true
            lastMovementElapsedMs = SystemClock.elapsedRealtime()
            observerJob = serviceScope.launch(Dispatchers.Main) {
                TrackingStateBus.uiVisible.collect { visible ->
                    if (visible) {
                        // Opening the app always resumes live GPS immediately
                        lastMovementElapsedMs = SystemClock.elapsedRealtime()
                    }
                    applyMode()
                }
            }
            watchdogJob = serviceScope.launch(Dispatchers.Main) {
                while (isActive) {
                    delay(WATCHDOG_INTERVAL_MS)
                    checkStillness()
                }
            }
        } else {
            applyMode()
        }

        syncWorkoutState()

        // Don't let Android silently restart GPS in the background after process death
        return START_NOT_STICKY
    }

    private fun syncWorkoutState() {
        val enabled = SharedPrefsSettingsStore(this).load().workoutSyncEnabled
        workoutJob?.cancel()
        workoutJob = serviceScope.launch {
            if (enabled && running) {
                walkExerciseController.startIfSupported()
            } else {
                walkExerciseController.stop()
            }
        }
    }

    /** Pick LIVE / BACKGROUND / PAUSED_STILL and (re)configure fused location accordingly. */
    private fun applyMode(forceRequest: Boolean = false) {
        if (!running) return
        val visible = TrackingStateBus.uiVisible.value
        val target = when {
            visible -> TrackingMode.LIVE
            currentMode == TrackingMode.PAUSED_STILL && !forceRequest -> TrackingMode.PAUSED_STILL
            else -> TrackingMode.BACKGROUND
        }
        if (target == currentMode && !forceRequest) return

        if (currentMode == TrackingMode.PAUSED_STILL && target != TrackingMode.PAUSED_STILL) {
            significantMotionSensor?.let { sensorManager?.cancelTriggerSensor(motionTrigger, it) }
        }

        when (target) {
            TrackingMode.LIVE -> requestUpdates(
                intervalMs = LIVE_INTERVAL_MS,
                minIntervalMs = LIVE_MIN_INTERVAL_MS,
                maxDelayMs = 0L,
                minDistanceM = LIVE_MIN_DISTANCE_M,
            )
            TrackingMode.BACKGROUND -> requestUpdates(
                intervalMs = BACKGROUND_INTERVAL_MS,
                minIntervalMs = BACKGROUND_MIN_INTERVAL_MS,
                maxDelayMs = BACKGROUND_MAX_UPDATE_DELAY_MS,
                minDistanceM = BACKGROUND_MIN_DISTANCE_M,
            )
            else -> Unit
        }
        setMode(target)
    }

    private fun requestUpdates(
        intervalMs: Long,
        minIntervalMs: Long,
        maxDelayMs: Long,
        minDistanceM: Float,
    ) {
        if (!hasLocationPermission()) {
            shutdown()
            return
        }
        val builder = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
            .setMinUpdateIntervalMillis(minIntervalMs)
            .setMinUpdateDistanceMeters(minDistanceM)
            .setWaitForAccurateLocation(false)
        if (maxDelayMs > 0L) {
            builder.setMaxUpdateDelayMillis(maxDelayMs)
        }
        try {
            // Re-requesting with the same callback replaces the previous request
            fusedClient.requestLocationUpdates(builder.build(), locationCallback, Looper.getMainLooper())
        } catch (_: SecurityException) {
            shutdown()
        }
    }

    private fun noteMovement(fix: GeoFix) {
        val aLat = anchorLat
        val aLon = anchorLon
        if (aLat == null || aLon == null ||
            MercatorMath.haversineMeters(aLat, aLon, fix.lat, fix.lon) > STILL_RADIUS_M
        ) {
            anchorLat = fix.lat
            anchorLon = fix.lon
            lastMovementElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    /**
     * Battery protection while backgrounded:
     * 1. After [STILL_TIMEOUT_MS] without leaving a [STILL_RADIUS_M] circle, turn GPS off and
     *    arm the low-power significant-motion trigger to wake up when walking resumes.
     * 2. After [AUTO_STOP_TIMEOUT_MS] with no movement at all, stop tracking automatically.
     */
    private fun checkStillness() {
        if (TrackingStateBus.uiVisible.value) return
        val stillFor = SystemClock.elapsedRealtime() - lastMovementElapsedMs

        if (stillFor >= AUTO_STOP_TIMEOUT_MS) {
            Log.d(TAG, "Stationary for ${stillFor / 1000}s, stopping background tracking")
            shutdown()
            return
        }

        if (currentMode != TrackingMode.BACKGROUND || stillFor < STILL_TIMEOUT_MS) return
        val sensor = significantMotionSensor ?: return // no wake-up sensor -> stay in low-rate mode

        val armed = sensorManager?.requestTriggerSensor(motionTrigger, sensor) == true
        if (!armed) return
        Log.d(TAG, "Standing still for ${stillFor / 1000}s, pausing GPS until motion")
        fusedClient.removeLocationUpdates(locationCallback)
        serviceScope.launch { fogEngine.resetTrack() }
        setMode(TrackingMode.PAUSED_STILL)
    }

    private fun setMode(mode: TrackingMode) {
        currentMode = mode
        TrackingStateBus.setMode(mode)
        if (running) {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildOngoingNotification(mode))
        }
    }

    private fun shutdown() {
        running = false
        observerJob?.cancel()
        watchdogJob?.cancel()
        fusedClient.removeLocationUpdates(locationCallback)
        significantMotionSensor?.let { sensorManager?.cancelTriggerSensor(motionTrigger, it) }
        currentMode = TrackingMode.OFF
        TrackingStateBus.setMode(TrackingMode.OFF)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasLocationPermission(): Boolean {
        return ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.tracking_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildOngoingNotification(mode: TrackingMode): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LocationTrackingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = getString(
            when (mode) {
                TrackingMode.PAUSED_STILL -> R.string.tracking_notification_text_paused
                TrackingMode.BACKGROUND -> R.string.tracking_notification_text_background
                else -> R.string.tracking_notification_text
            }
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.tracking_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_ongoing_minimap)
            .setContentIntent(pendingIntent)
            .addAction(0, getString(R.string.tracking_action_stop), stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        val ongoingStatus = Status.Builder()
            .addTemplate(
                getString(
                    if (mode == TrackingMode.PAUSED_STILL) R.string.ongoing_status_paused
                    else R.string.ongoing_status_template
                )
            )
            .build()

        val ongoingActivity = OngoingActivity.Builder(this, NOTIFICATION_ID, builder)
            .setStaticIcon(R.drawable.ic_ongoing_minimap)
            .setTouchIntent(pendingIntent)
            .setStatus(ongoingStatus)
            .build()
        ongoingActivity.apply(this)

        return builder.build()
    }

    private fun triggerDiscoveryHaptic() {
        val vibratorManager = getSystemService(VibratorManager::class.java) ?: return
        val vibrator = vibratorManager.defaultVibrator
        val pattern = VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 120), -1)
        vibrator.vibrate(pattern)
    }

    override fun onDestroy() {
        running = false
        workoutJob?.cancel()
        if (::walkExerciseController.isInitialized) {
            val controller = walkExerciseController
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                controller.stop()
            }
        }
        if (::fixBatchQueue.isInitialized) {
            fixBatchQueue.close()
        }
        fusedClient.removeLocationUpdates(locationCallback)
        significantMotionSensor?.let { sensorManager?.cancelTriggerSensor(motionTrigger, it) }
        TrackingStateBus.setMode(TrackingMode.OFF)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "LocationTracking"
        private const val CHANNEL_ID = "minimap_tracking"
        private const val NOTIFICATION_ID = 1001

        // LIVE: minimap on screen
        private const val LIVE_INTERVAL_MS = 4_000L
        private const val LIVE_MIN_INTERVAL_MS = 2_000L
        private const val LIVE_MIN_DISTANCE_M = 5f

        // BACKGROUND: wrist down / ambient / app closed while walking (batched every 45–60 s)
        private const val BACKGROUND_INTERVAL_MS = 45_000L
        private const val BACKGROUND_MIN_INTERVAL_MS = 30_000L
        private const val BACKGROUND_MAX_UPDATE_DELAY_MS = 60_000L
        private const val BACKGROUND_MIN_DISTANCE_M = 15f

        // PAUSED_STILL: stay within 25 m for 3 minutes -> GPS off until significant motion
        // AUTO_STOP: no movement for 20 minutes while backgrounded -> stop service automatically
        private const val STILL_RADIUS_M = 25.0
        private const val STILL_TIMEOUT_MS = 3L * 60L * 1000L
        private const val AUTO_STOP_TIMEOUT_MS = 20L * 60L * 1000L
        private const val WATCHDOG_INTERVAL_MS = 30_000L

        private const val MAX_ACCEPTED_ACCURACY_M = 65f

        const val ACTION_START = "com.ntwey.minimap.action.START"
        const val ACTION_STOP = "com.ntwey.minimap.action.STOP"
        const val ACTION_SYNC_WORKOUT = "com.ntwey.minimap.action.SYNC_WORKOUT"

        fun start(context: Context) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun syncWorkoutPreference(context: Context) {
            if (!TrackingStateBus.isTracking.value) return
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_SYNC_WORKOUT
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LocationTrackingService::class.java))
        }
    }
}

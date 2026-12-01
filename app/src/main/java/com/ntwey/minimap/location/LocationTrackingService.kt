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
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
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
import com.ntwey.minimap.MainActivity
import com.ntwey.minimap.R
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.data.db.PoiEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class GeoFix(
    val lat: Double,
    val lon: Double,
    val accuracyMeters: Float,
    val timestampMs: Long,
)

/**
 * Process-wide reactive bus connecting [LocationTrackingService] to the Wear OS UI.
 */
object TrackingStateBus {
    private val _latestFix = MutableStateFlow<GeoFix?>(null)
    val latestFix: StateFlow<GeoFix?> = _latestFix.asStateFlow()

    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()

    private val _discoveries = MutableSharedFlow<PoiEntity>(extraBufferCapacity = 8)
    val discoveries: SharedFlow<PoiEntity> = _discoveries.asSharedFlow()

    internal fun emitFix(fix: GeoFix) {
        _latestFix.value = fix
    }

    internal fun setTracking(active: Boolean) {
        _isTracking.value = active
    }

    internal fun emitDiscovery(poi: PoiEntity) {
        _discoveries.tryEmit(poi)
    }
}

/**
 * Foreground location service tuned for Pixel Watch 3 battery life:
 * - Polls every ~5s only when the user moves >= 8m.
 * - Automatically borrows paired phone GPS when nearby via FusedLocationProviderClient.
 * - Exposes a Wear OS Ongoing Activity chip so tracking survives wrist-down ambient periods.
 */
class LocationTrackingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var fogEngine: FogDiscoveryEngine

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            // Ignore wildly inaccurate cold-start fixes (> 65 m) so fog doesn't smudge falsely
            if (loc.hasAccuracy() && loc.accuracy > MAX_ACCEPTED_ACCURACY_M) return

            val fix = GeoFix(
                lat = loc.latitude,
                lon = loc.longitude,
                accuracyMeters = loc.accuracy,
                timestampMs = loc.time,
            )
            TrackingStateBus.emitFix(fix)

            serviceScope.launch {
                val step = fogEngine.onPositionUpdate(fix.lat, fix.lon)
                if (step.newlyDiscoveredPois.isNotEmpty()) {
                    triggerDiscoveryHaptic()
                    step.newlyDiscoveredPois.forEach { TrackingStateBus.emitDiscovery(it) }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        val dao = AppDatabase.getInstance(this).minimapDao()
        fogEngine = FogDiscoveryEngine(RoomFogStore(dao))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTracking()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!hasLocationPermission()) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildOngoingNotification()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )

        startLocationUpdates()
        return START_STICKY
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission()) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS)
            .setMinUpdateIntervalMillis(MIN_UPDATE_INTERVAL_MS)
            .setMinUpdateDistanceMeters(MIN_UPDATE_DISTANCE_M)
            .build()

        try {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            TrackingStateBus.setTracking(true)
        } catch (_: SecurityException) {
            TrackingStateBus.setTracking(false)
            stopSelf()
        }
    }

    private fun stopTracking() {
        fusedClient.removeLocationUpdates(locationCallback)
        TrackingStateBus.setTracking(false)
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

    private fun buildOngoingNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.tracking_notification_title))
            .setContentText(getString(R.string.tracking_notification_text))
            .setSmallIcon(R.drawable.ic_ongoing_minimap)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        val ongoingStatus = Status.Builder()
            .addTemplate(getString(R.string.ongoing_status_template))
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
        stopTracking()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "minimap_tracking"
        private const val NOTIFICATION_ID = 1001
        private const val UPDATE_INTERVAL_MS = 5_000L
        private const val MIN_UPDATE_INTERVAL_MS = 3_000L
        private const val MIN_UPDATE_DISTANCE_M = 8f
        private const val MAX_ACCEPTED_ACCURACY_M = 65f

        const val ACTION_START = "com.ntwey.minimap.action.START"
        const val ACTION_STOP = "com.ntwey.minimap.action.STOP"

        fun start(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}

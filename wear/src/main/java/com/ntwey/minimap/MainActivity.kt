package com.ntwey.minimap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.InputDeviceCompat
import androidx.core.view.MotionEventCompat
import androidx.core.view.ViewConfigurationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.material.MaterialTheme
import com.ntwey.minimap.location.CompassManager
import com.ntwey.minimap.location.LocationTrackingService
import com.ntwey.minimap.location.TrackingPreferences
import com.ntwey.minimap.location.TrackingStateBus
import com.ntwey.minimap.ui.MinimapScreen
import com.ntwey.minimap.ui.MinimapViewModel
import kotlinx.coroutines.launch
import kotlin.math.floor

class MainActivity : ComponentActivity() {

    private val viewModel: MinimapViewModel by viewModels()
    private lateinit var compassManager: CompassManager

    private var isAmbient by mutableStateOf(false)
    private var burnInProtectionRequired by mutableStateOf(false)
    private var ambientTick by mutableIntStateOf(0)
    private var hasLocationPermission by mutableStateOf(false)
    private var hasApproximateOnly by mutableStateOf(false)
    private var permissionPermanentlyDenied by mutableStateOf(false)
    private var rationaleBeforeRequest = false
    private var isActivityResumed = false
    private var isOverlayOpen = false
    private var lastHapticZoomBucket: Int = -1

    private val ambientCallback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            isAmbient = true
            burnInProtectionRequired = ambientDetails.burnInProtectionRequired
            ambientTick = 0
            compassManager.stop()
            syncUiVisibility()
        }

        override fun onExitAmbient() {
            isAmbient = false
            burnInProtectionRequired = false
            if (isActivityResumed) {
                compassManager.start()
            }
            syncUiVisibility()
        }

        override fun onUpdateAmbient() {
            ambientTick += 1
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val fineGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            checkCoarseLocationGranted()
        val rationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        hasLocationPermission = fineGranted
        hasApproximateOnly = !fineGranted && coarseGranted
        // Only treat as permanently denied when Android has already asked before and stopped
        // offering a rationale (avoids false "Enable in Settings" when dismissing once — fixes B10).
        permissionPermanentlyDenied = !fineGranted &&
            !rationaleAfter &&
            (rationaleBeforeRequest || TrackingPreferences.hasAskedLocationPermission(this))
        TrackingPreferences.markLocationPermissionAsked(this)
        if (fineGranted) {
            TrackingPreferences.setEnabledByUser(this, true)
            LocationTrackingService.start(this)
        }
    }

    private var pendingWorkoutSettings: com.ntwey.minimap.data.AppSettings? = null

    private val workoutPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val pending = pendingWorkoutSettings ?: return@registerForActivityResult
        pendingWorkoutSettings = null
        val activityGranted = results[Manifest.permission.ACTIVITY_RECOGNITION] == true ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACTIVITY_RECOGNITION,
            ) == PackageManager.PERMISSION_GRANTED
        val bodySensorsGranted = results[Manifest.permission.BODY_SENSORS] == true ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BODY_SENSORS,
            ) == PackageManager.PERMISSION_GRANTED
        val effective = pending.copy(workoutSyncEnabled = activityGranted || bodySensorsGranted)
        viewModel.updateSettings(effective)
        LocationTrackingService.syncWorkoutPreference(this)
    }

    private fun handleUpdateSettings(next: com.ntwey.minimap.data.AppSettings) {
        val previous = viewModel.uiState.value.settings
        if (next.workoutSyncEnabled && !previous.workoutSyncEnabled) {
            val missing = buildList {
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACTIVITY_RECOGNITION,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.ACTIVITY_RECOGNITION)
                }
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.BODY_SENSORS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.BODY_SENSORS)
                }
            }
            if (missing.isNotEmpty()) {
                pendingWorkoutSettings = next
                workoutPermissionLauncher.launch(missing.toTypedArray())
                return
            }
        }
        viewModel.updateSettings(next)
        if (next.workoutSyncEnabled != previous.workoutSyncEnabled) {
            LocationTrackingService.syncWorkoutPreference(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        compassManager = CompassManager(this)
        lifecycle.addObserver(AmbientLifecycleObserver(this, ambientCallback))

        // Pause collectors while stopped so background fixes don't recompute GeomagneticField (fixes B11)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    compassManager.azimuthDegrees.collect { deg ->
                        if (!viewModel.uiState.value.isSimWalking) {
                            viewModel.updateAzimuth(deg)
                        }
                    }
                }
                launch {
                    compassManager.needsCalibration.collect { needsCal ->
                        viewModel.updateCompassCalibration(needsCal)
                    }
                }
                // Feed real GPS coordinates to CompassManager for True North magnetic declination
                launch {
                    TrackingStateBus.latestFix.collect { fix ->
                        if (fix != null) {
                            compassManager.updateLocation(fix.lat, fix.lon)
                        }
                    }
                }
            }
        }

        // Service start happens once in onResume() to avoid duplicate startup calls (fixes B12)
        refreshPermissionFlags()

        setContent {
            MaterialTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val reader by viewModel.tileReader.collectAsStateWithLifecycle()
                MinimapScreen(
                    state = state,
                    tileReader = reader,
                    azimuthDegrees = viewModel.azimuthDegrees,
                    isAmbient = isAmbient,
                    burnInProtectionRequired = burnInProtectionRequired,
                    ambientTick = ambientTick,
                    hasLocationPermission = hasLocationPermission,
                    hasApproximateOnly = hasApproximateOnly,
                    permissionPermanentlyDenied = permissionPermanentlyDenied,
                    onRequestPermission = ::requestRequiredPermissions,
                    onOpenAppSettings = ::openAppSettings,
                    onToggleTracking = ::toggleTracking,
                    onResetProgress = viewModel::resetProgress,
                    onPoiTap = viewModel::toggleInterestedPoi,
                    onGuideToPoi = viewModel::guideToPoi,
                    onTogglePinNearest = viewModel::togglePinNearestPoi,
                    onToggleHeadingUp = viewModel::toggleHeadingUp,
                    onToggleSimWalk = viewModel::toggleSimWalk,
                    onUpdateSettings = ::handleUpdateSettings,
                    onSelectCity = viewModel::selectCityPack,
                    onOverlayOpenChanged = { isOverlayOpen = it },
                )
            }
        }
    }

    /**
     * Intercepts Pixel Watch 3 rotating crown events at the Activity level so crown zoom
     * always works on the map, while yielding rotary events to Compose when the Landmark Codex
     * or a modal overlay is open.
     */
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (!isAmbient &&
            !isOverlayOpen &&
            ev.action == MotionEvent.ACTION_SCROLL &&
            ev.isFromSource(InputDeviceCompat.SOURCE_ROTARY_ENCODER)
        ) {
            val scrollFactor = ViewConfigurationCompat.getScaledVerticalScrollFactor(
                ViewConfiguration.get(this),
                this,
            )
            val scrollPixels = ev.getAxisValue(MotionEventCompat.AXIS_SCROLL) * scrollFactor
            val zoomDelta = (scrollPixels / CROWN_PIXELS_PER_ZOOM).coerceIn(-0.6f, 0.6f)
            if (zoomDelta != 0f) {
                viewModel.adjustZoom(zoomDelta)
                val bucket = floor(viewModel.uiState.value.zoom * 2f).toInt()
                if (bucket != lastHapticZoomBucket) {
                    lastHapticZoomBucket = bucket
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        refreshPermissionFlags()
        syncUiVisibility()
        viewModel.reloadCityPackIfChanged()
        if (hasLocationPermission &&
            TrackingPreferences.isEnabledByUser(this) &&
            !TrackingStateBus.isTracking.value
        ) {
            LocationTrackingService.start(this)
        }
        if (!isAmbient) {
            compassManager.start()
        }
    }

    override fun onPause() {
        isActivityResumed = false
        syncUiVisibility()
        compassManager.stop()
        super.onPause()
    }

    private fun syncUiVisibility() {
        TrackingStateBus.setUiVisible(isActivityResumed && !isAmbient)
    }

    private fun toggleTracking() {
        if (!hasLocationPermission) {
            if (permissionPermanentlyDenied || hasApproximateOnly) openAppSettings()
            else requestRequiredPermissions()
            return
        }
        if (TrackingStateBus.isTracking.value) {
            TrackingPreferences.setEnabledByUser(this, false)
            LocationTrackingService.stop(this)
        } else {
            TrackingPreferences.setEnabledByUser(this, true)
            LocationTrackingService.start(this)
        }
    }

    private fun refreshPermissionFlags() {
        val fine = checkFineLocationGranted()
        val coarse = checkCoarseLocationGranted()
        hasLocationPermission = fine
        hasApproximateOnly = !fine && coarse
        if (fine) {
            permissionPermanentlyDenied = false
        }
    }

    private fun checkFineLocationGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkCoarseLocationGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        rationaleBeforeRequest = ActivityCompat.shouldShowRequestPermissionRationale(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        )
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        startActivity(intent)
    }

    companion object {
        private const val CROWN_PIXELS_PER_ZOOM = 110f
    }
}

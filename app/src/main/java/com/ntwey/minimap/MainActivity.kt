package com.ntwey.minimap

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.material.MaterialTheme
import com.ntwey.minimap.location.CompassManager
import com.ntwey.minimap.location.LocationTrackingService
import com.ntwey.minimap.ui.MinimapScreen
import com.ntwey.minimap.ui.MinimapViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MinimapViewModel by viewModels()
    private lateinit var compassManager: CompassManager

    private var isAmbient by mutableStateOf(false)
    private var hasLocationPermission by mutableStateOf(false)

    private val ambientCallback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            isAmbient = true
            compassManager.stop()
        }

        override fun onExitAmbient() {
            isAmbient = false
            compassManager.start()
        }

        override fun onUpdateAmbient() = Unit
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true
        hasLocationPermission = granted
        if (granted) {
            LocationTrackingService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        compassManager = CompassManager(this)
        lifecycle.addObserver(AmbientLifecycleObserver(this, ambientCallback))

        lifecycleScope.launch {
            compassManager.azimuthDegrees.collect { deg ->
                if (!viewModel.uiState.value.isSimWalking) {
                    viewModel.updateAzimuth(deg)
                }
            }
        }

        hasLocationPermission = checkFineLocationGranted()
        if (hasLocationPermission) {
            LocationTrackingService.start(this)
        }

        setContent {
            MaterialTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                MinimapScreen(
                    state = state,
                    tileReader = viewModel.tileReader,
                    isAmbient = isAmbient,
                    hasLocationPermission = hasLocationPermission,
                    onRequestPermission = ::requestRequiredPermissions,
                    onCrownZoomDelta = viewModel::adjustZoom,
                    onToggleHeadingUp = viewModel::toggleHeadingUp,
                    onToggleSimWalk = viewModel::toggleSimWalk,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasLocationPermission = checkFineLocationGranted()
        if (!isAmbient) {
            compassManager.start()
        }
    }

    override fun onPause() {
        compassManager.stop()
        super.onPause()
    }

    private fun checkFineLocationGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        )
    }
}

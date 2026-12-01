package com.ntwey.minimap.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Text
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.location.TrackingMode
import java.util.Locale
import kotlin.math.roundToInt

private val PillBg = Color(0xB80A0D10)
private val GoldAccent = Color(0xFFE8B949)
private val CyanAccent = Color(0xFF38BDF8)
private val LiveGreen = Color(0xFF4ADE80)
private val DangerRed = Color(0xFFEF4444)
private val MutedSlate = Color(0xFF94A3B8)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MinimapScreen(
    state: MinimapUiState,
    tileReader: MBTilesReader?,
    isAmbient: Boolean,
    burnInProtectionRequired: Boolean = false,
    ambientTick: Int = 0,
    hasLocationPermission: Boolean,
    hasApproximateOnly: Boolean = false,
    permissionPermanentlyDenied: Boolean = false,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onToggleTracking: () -> Unit,
    onResetProgress: () -> Unit,
    onPoiTap: (String) -> Unit,
    onTogglePinNearest: () -> Unit,
    onToggleHeadingUp: () -> Unit,
    onToggleSimWalk: () -> Unit,
) {
    if (isAmbient) {
        AmbientMinimapView(
            state = state,
            burnInProtectionRequired = burnInProtectionRequired,
            ambientTick = ambientTick,
        )
        return
    }

    var showResetConfirm by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        MinimapCanvas(
            state = state,
            tileReader = tileReader,
            onPoiTap = onPoiTap,
        )

        // Top discovery progress & live zoom pill (+ GPS mode toggle & active walking target readout)
        // Long-press the progress pill to open the Reset Progress confirmation dialog.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 10.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(PillBg)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { showResetConfirm = true },
                    )
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "? %d/%d · Z%.1f",
                        state.discoveredCount,
                        state.totalPoiCount,
                        state.zoom,
                    ),
                    color = GoldAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasLocationPermission && !state.isSimWalking) {
                    val (gpsLabel, gpsColor) = when (state.trackingMode) {
                        TrackingMode.LIVE -> "● GPS" to LiveGreen
                        TrackingMode.BACKGROUND -> "● ECO" to CyanAccent
                        TrackingMode.PAUSED_STILL -> "● IDLE" to GoldAccent
                        TrackingMode.OFF -> "GPS OFF" to MutedSlate
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xD90A0D10))
                            .clickable(onClick = onToggleTracking)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = gpsLabel,
                            color = gpsColor,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                state.activeRoute?.let { route ->
                    val meters = route.totalDistanceMeters.roundToInt()
                    val distText = if (meters >= 1000) {
                        String.format(Locale.US, "%.1f km", meters / 1000.0)
                    } else {
                        "$meters m"
                    }
                    val prefix = if (route.isStreetRouted) "→" else "~"
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xD90A0D10))
                            .clickable(onClick = onTogglePinNearest)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "$prefix $distText",
                            color = CyanAccent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            if (state.compassNeedsCalibration && !state.isSimWalking) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xD90A0D10))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "Calibrate compass (∞)",
                        color = GoldAccent,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // Discovery toast banner when a '?' landmark is uncovered
        AnimatedVisibility(
            visible = state.activeDiscovery != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 20.dp),
        ) {
            state.activeDiscovery?.let { poi ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xE60A0D10))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "DISCOVERED",
                        color = GoldAccent,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = poi.name,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = poi.hint,
                        color = MutedSlate,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Bottom compact control pills (Orientation, Pin Interested '?', Sim Walk)
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp),
        ) {
            CompactPill(
                label = if (state.headingUp) "HDG" else "N-UP",
                highlighted = state.headingUp,
                highlightColor = GoldAccent,
                onClick = onToggleHeadingUp,
            )
            CompactPill(
                label = if (state.interestedPoiId != null) "CLR ?" else "GO ?",
                highlighted = state.interestedPoiId != null,
                highlightColor = CyanAccent,
                onClick = onTogglePinNearest,
            )
            CompactPill(
                label = if (state.isSimWalking) "STOP" else "SIM",
                highlighted = state.isSimWalking,
                highlightColor = GoldAccent,
                onClick = onToggleSimWalk,
            )
        }

        // Permission prompt overlay if precise GPS hasn't been granted yet (can still use SIM)
        if (!hasLocationPermission && !state.isSimWalking) {
            val useSettings = permissionPermanentlyDenied || hasApproximateOnly
            val promptMessage = when {
                hasApproximateOnly -> "Precise GPS needed to clear fog of war"
                permissionPermanentlyDenied -> "Enable Precise Location in Settings"
                else -> "Allow GPS to clear fog of war"
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC000000)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    Text(
                        text = promptMessage,
                        color = Color.White,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                    )
                    Button(
                        onClick = if (useSettings) onOpenAppSettings else onRequestPermission,
                        colors = ButtonDefaults.buttonColors(
                            backgroundColor = GoldAccent,
                            contentColor = Color.Black,
                        ),
                    ) {
                        Text(
                            text = if (useSettings) "Settings" else "Grant",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        text = "Or try Sim Walk",
                        color = MutedSlate,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable(onClick = onToggleSimWalk),
                    )
                }
            }
        }

        // Confirmation overlay for resetting all fog-of-war & '?' discovery progress
        if (showResetConfirm) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE0000000))
                    .clickable { showResetConfirm = false },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    Text(
                        text = "Reset fog & all discoveries?",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CompactPill(
                            label = "Cancel",
                            highlighted = false,
                            highlightColor = MutedSlate,
                            onClick = { showResetConfirm = false },
                        )
                        CompactPill(
                            label = "Reset",
                            highlighted = true,
                            highlightColor = DangerRed,
                            onClick = {
                                showResetConfirm = false
                                onResetProgress()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactPill(
    label: String,
    highlighted: Boolean,
    highlightColor: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (highlighted) highlightColor else PillBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            color = if (highlighted) Color.Black else Color(0xFFCBD5E1),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

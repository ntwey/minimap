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
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Text
import com.ntwey.minimap.R
import com.ntwey.minimap.data.AppSettings
import com.ntwey.minimap.data.DistanceFormatter
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.location.TrackingMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
    azimuthDegrees: StateFlow<Float> = MutableStateFlow(state.azimuthDegrees),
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
    onGuideToPoi: (String) -> Unit = onPoiTap,
    onTogglePinNearest: () -> Unit,
    onToggleHeadingUp: () -> Unit,
    onToggleSimWalk: () -> Unit,
    onUpdateSettings: (AppSettings) -> Unit = {},
    onSelectCity: (String?) -> Unit = {},
    onOverlayOpenChanged: (Boolean) -> Unit = {},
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
    var showCodex by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    val hasBlockingOverlay = showCodex || showSettings || showResetConfirm ||
        (!hasLocationPermission && !state.isSimWalking)
    androidx.compose.runtime.LaunchedEffect(hasBlockingOverlay) {
        onOverlayOpenChanged(hasBlockingOverlay)
    }

    if (showSettings) {
        SettingsScreen(
            settings = state.settings,
            availableCities = state.availableCities,
            onUpdateSettings = onUpdateSettings,
            onSelectCity = onSelectCity,
            onResetProgress = onResetProgress,
            onClose = { showSettings = false },
        )
        return
    }

    if (showCodex) {
        LandmarkCodexScreen(
            state = state,
            onGuideToPoi = onGuideToPoi,
            onOpenSettings = {
                showCodex = false
                showSettings = true
            },
            onClose = { showCodex = false },
        )
        return
    }

    val nearestSummary = state.nearestUndiscovered
    val canvasContentDesc = if (nearestSummary != null) {
        val distMeters = nearestSummary.second.roundToInt()
        androidx.compose.ui.res.pluralStringResource(
            R.plurals.cd_minimap_canvas_nearest,
            distMeters,
            nearestSummary.first.name,
            distMeters,
        )
    } else {
        stringResource(R.string.cd_minimap_canvas_empty)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        MinimapCanvas(
            state = state,
            tileReader = tileReader,
            onPoiTap = onPoiTap,
            modifier = Modifier.semantics {
                contentDescription = canvasContentDesc
            },
            azimuthDegrees = azimuthDegrees,
        )

        // Top discovery progress & live zoom pill (+ GPS mode toggle & active walking target readout)
        // Tap the progress pill to open the Landmark Codex; long-press to open Reset Progress.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 8.dp),
        ) {
            val progressDesc = androidx.compose.ui.res.pluralStringResource(
                R.plurals.cd_progress_pill,
                state.totalPoiCount,
                state.discoveredCount,
                state.totalPoiCount,
                state.zoom,
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 28.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = progressDesc
                    }
                    .combinedClickable(
                        onClick = { showCodex = true },
                        onLongClick = { showResetConfirm = true },
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(PillBg)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.hud_progress_zoom,
                            state.discoveredCount,
                            state.totalPoiCount,
                            state.zoom,
                        ),
                        color = GoldAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasLocationPermission && !state.isSimWalking) {
                    val (gpsLabelRes, gpsColor) = when (state.trackingMode) {
                        TrackingMode.LIVE -> R.string.gps_mode_live to LiveGreen
                        TrackingMode.BACKGROUND -> R.string.gps_mode_eco to CyanAccent
                        TrackingMode.PAUSED_STILL -> R.string.gps_mode_idle to GoldAccent
                        TrackingMode.OFF -> R.string.gps_mode_off to MutedSlate
                    }
                    val gpsLabel = stringResource(gpsLabelRes)
                    val gpsContentDesc = stringResource(R.string.cd_toggle_gps, gpsLabel)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 32.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = gpsContentDesc
                            }
                            .clickable(onClick = onToggleTracking),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD90A0D10))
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
                }

                state.activeRoute?.let { route ->
                    val distText = DistanceFormatter.formatMeters(
                        route.totalDistanceMeters,
                        state.settings.useImperialUnits,
                    )
                    val turn = state.upcomingTurn
                    val routeLabel = when {
                        turn != null && turn.distanceMeters <= 45.0 ->
                            stringResource(R.string.route_chip_turn, turn.direction.symbol, distText)
                        route.isStreetRouted -> stringResource(R.string.route_chip_street, distText)
                        else -> stringResource(R.string.route_chip_direct, distText)
                    }
                    val routeContentDesc = stringResource(R.string.cd_clear_route, distText)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 32.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = routeContentDesc
                            }
                            .clickable(onClick = onTogglePinNearest),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD90A0D10))
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = routeLabel,
                                color = CyanAccent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                // F3: "Witcher Senses" proximity indicator when within 150 m of an undiscovered '?'
                if (state.sonarIntensity > 0f && state.activeRoute == null) {
                    val nearestMeters = state.nearestUndiscovered?.second?.roundToInt()
                    if (nearestMeters != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD90A0D10))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.sonar_nearby_badge, nearestMeters),
                                color = GoldAccent,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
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
                        text = stringResource(R.string.compass_calibrate_hint),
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
                        text = stringResource(R.string.banner_discovered),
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
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp),
        ) {
            val orientationLabel = stringResource(
                if (state.headingUp) R.string.pill_heading_up else R.string.pill_north_up
            )
            CompactPill(
                label = orientationLabel,
                contentDesc = stringResource(R.string.cd_toggle_orientation, orientationLabel),
                highlighted = state.headingUp,
                highlightColor = GoldAccent,
                onClick = onToggleHeadingUp,
            )
            CompactPill(
                label = stringResource(
                    if (state.interestedPoiId != null) R.string.pill_clear_poi else R.string.pill_pin_poi
                ),
                contentDesc = stringResource(
                    if (state.interestedPoiId != null) R.string.cd_clear_pinned_action
                    else R.string.cd_pin_nearest_action
                ),
                highlighted = state.interestedPoiId != null,
                highlightColor = CyanAccent,
                onClick = onTogglePinNearest,
            )
            CompactPill(
                label = stringResource(
                    if (state.isSimWalking) R.string.pill_sim_stop else R.string.pill_sim_start
                ),
                contentDesc = stringResource(
                    if (state.isSimWalking) R.string.cd_sim_stop else R.string.cd_sim_start
                ),
                highlighted = state.isSimWalking,
                highlightColor = GoldAccent,
                onClick = onToggleSimWalk,
            )
        }

        // Permission prompt overlay if precise GPS hasn't been granted yet (can still use SIM)
        if (!hasLocationPermission && !state.isSimWalking) {
            val useSettings = permissionPermanentlyDenied || hasApproximateOnly
            val promptMessage = stringResource(
                when {
                    hasApproximateOnly -> R.string.perm_precise_needed
                    permissionPermanentlyDenied -> R.string.perm_enable_in_settings
                    else -> R.string.perm_allow_gps
                }
            )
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
                            text = stringResource(
                                if (useSettings) R.string.action_settings else R.string.action_grant
                            ),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                            .semantics { role = Role.Button }
                            .clickable(onClick = onToggleSimWalk),
                    ) {
                        Text(
                            text = stringResource(R.string.action_try_sim_walk),
                            color = MutedSlate,
                            fontSize = 11.sp,
                        )
                    }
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
                        text = stringResource(R.string.reset_confirm_title),
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val cancelLabel = stringResource(R.string.action_cancel)
                        val resetLabel = stringResource(R.string.action_reset)
                        CompactPill(
                            label = cancelLabel,
                            contentDesc = cancelLabel,
                            highlighted = false,
                            highlightColor = MutedSlate,
                            onClick = { showResetConfirm = false },
                        )
                        CompactPill(
                            label = resetLabel,
                            contentDesc = resetLabel,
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
    contentDesc: String,
    highlighted: Boolean,
    highlightColor: Color,
    onClick: () -> Unit,
) {
    // Generous 48x36dp outer hit target while keeping a sleek visual pill for round watch bezels (P5)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
            .semantics {
                role = Role.Button
                contentDescription = contentDesc
            }
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (highlighted) highlightColor else PillBg)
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
}

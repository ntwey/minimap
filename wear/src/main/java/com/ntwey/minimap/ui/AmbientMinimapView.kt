package com.ntwey.minimap.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.ntwey.minimap.R
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.roundToInt

/**
 * Ultra-low-power Always-On Display (Ambient Mode) screen for the Pixel Watch 3 LTPO OLED panel.
 * Keeps >95% of pixels pure `#000000` while showing a North-up compass reference (`N` tick at
 * 12 o'clock + cardinal direction label) so the bearing arrow is unambiguous even with the
 * compass sensor powered down, plus subtle pixel shifting when [burnInProtectionRequired] is set.
 */
@Composable
fun AmbientMinimapView(
    state: MinimapUiState,
    modifier: Modifier = Modifier,
    burnInProtectionRequired: Boolean = false,
    ambientTick: Int = 0,
) {
    val density = LocalDensity.current
    val northTextSizePx = with(density) { 10.sp.toPx() }
    val rimInsetPx = with(density) { 8.dp.toPx() }
    val ringStrokePx = with(density) { 1.2.dp.toPx() }
    val tickStrokePx = with(density) { 1.6.dp.toPx() }
    val tickOuterPx = with(density) { 2.5.dp.toPx() }
    val tickInnerPx = with(density) { 4.dp.toPx() }
    val northBaselineOffsetPx = with(density) { 15.dp.toPx() }
    val pointerTipOffsetPx = with(density) { 3.dp.toPx() }
    val pointerBaseOffsetPx = with(density) { 15.dp.toPx() }
    val pointerHalfWidthPx = with(density) { 6.dp.toPx() }
    val shiftStepPx = with(density) { 3.dp.roundToPx() }.coerceAtLeast(1)

    val activeRoute = state.activeRoute
    val nearest = state.nearestUndiscovered
    val pointerBearing = state.nextStepBearingDegrees ?: nearest?.let { (poi, _) ->
        MercatorMath.bearingDegrees(state.lat, state.lon, poi.lat, poi.lon)
    }
    val distanceMeters = activeRoute?.totalDistanceMeters ?: nearest?.second
    val isStreetGuidance = activeRoute != null

    val northPaint = remember(northTextSizePx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#8A8A8A")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = northTextSizePx
        }
    }

    // Reused Path avoids allocating a new object on every ambient draw pass (fixes P7)
    val pointerPath = remember { Path() }

    // Subtle 4-step pixel shift once per minute when Wear OS requests OLED burn-in protection
    val shiftPx = if (burnInProtectionRequired) {
        when (ambientTick and 3) {
            1 -> IntOffset(shiftStepPx, shiftStepPx)
            2 -> IntOffset(-shiftStepPx, shiftStepPx)
            3 -> IntOffset(0, -shiftStepPx)
            else -> IntOffset.Zero
        }
    } else {
        IntOffset.Zero
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .offset { shiftPx },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension / 2f - rimInsetPx

                drawCircle(
                    color = Color(0xFF3A3A3A),
                    radius = radius,
                    center = center,
                    style = Stroke(width = ringStrokePx),
                )

                // North-up reference tick + 'N' at 12 o'clock (compass sensor is off in ambient mode)
                drawLine(
                    color = Color(0xFF7A7A7A),
                    start = Offset(center.x, center.y - radius - tickOuterPx),
                    end = Offset(center.x, center.y - radius + tickInnerPx),
                    strokeWidth = tickStrokePx,
                )
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(
                        "N",
                        center.x,
                        center.y - radius + northBaselineOffsetPx,
                        northPaint,
                    )
                }

                if (pointerBearing != null) {
                    rotate(degrees = pointerBearing, pivot = center) {
                        pointerPath.reset()
                        pointerPath.moveTo(center.x, center.y - radius + pointerTipOffsetPx)
                        pointerPath.lineTo(center.x + pointerHalfWidthPx, center.y - radius + pointerBaseOffsetPx)
                        pointerPath.lineTo(center.x - pointerHalfWidthPx, center.y - radius + pointerBaseOffsetPx)
                        pointerPath.close()
                        drawPath(
                            pointerPath,
                            color = if (isStreetGuidance) Color(0xFF38BDF8) else Color(0xFFB89640),
                            style = Stroke(width = tickStrokePx),
                        )
                    }
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                if (distanceMeters != null) {
                    val meters = distanceMeters.roundToInt()
                    val distLabel = if (meters >= 1000) {
                        stringResource(R.string.distance_km, meters / 1000.0)
                    } else {
                        stringResource(R.string.distance_m, meters)
                    }
                    val formatted = if (isStreetGuidance) {
                        stringResource(R.string.ambient_route_distance, distLabel)
                    } else {
                        stringResource(R.string.ambient_nearest_distance, distLabel)
                    }
                    Text(
                        text = formatted,
                        color = if (isStreetGuidance) Color(0xFF7DD3FC) else Color(0xFFC8A951),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (pointerBearing != null) {
                        Text(
                            text = stringResource(
                                R.string.ambient_north_cardinal,
                                bearingToCardinal(pointerBearing),
                            ),
                            color = Color(0xFF8A8A8A),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    // Distinguish "all landmarks found" from "no landmarks loaded yet" (fixes B17)
                    val emptyLabel = if (state.totalPoiCount > 0) {
                        stringResource(R.string.ambient_all_found)
                    } else {
                        stringResource(R.string.ambient_no_landmarks)
                    }
                    Text(
                        text = emptyLabel,
                        color = Color(0xFF9CA3AF),
                        fontSize = 16.sp,
                    )
                }
                Text(
                    text = stringResource(
                        R.string.ambient_progress_count,
                        state.discoveredCount,
                        state.totalPoiCount,
                    ),
                    color = Color(0xFF6B7280),
                    fontSize = 13.sp,
                )
            }
        }
    }
}

private fun bearingToCardinal(degrees: Float): String {
    val norm = ((degrees % 360f) + 360f) % 360f
    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    return dirs[((norm + 22.5f) / 45f).toInt() and 7]
}

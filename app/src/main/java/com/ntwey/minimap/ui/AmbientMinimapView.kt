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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.ntwey.minimap.data.tiles.MercatorMath
import java.util.Locale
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
    burnInProtectionRequired: Boolean = false,
    ambientTick: Int = 0,
    modifier: Modifier = Modifier,
) {
    val activeRoute = state.activeRoute
    val nearest = state.nearestUndiscovered
    val pointerBearing = state.nextStepBearingDegrees ?: nearest?.let { (poi, _) ->
        MercatorMath.bearingDegrees(state.lat, state.lon, poi.lat, poi.lon)
    }
    val distanceMeters = activeRoute?.totalDistanceMeters ?: nearest?.second
    val isStreetGuidance = activeRoute != null

    val northPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#8A8A8A")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 15f
        }
    }

    // Subtle 4-step pixel shift once per minute when Wear OS requests OLED burn-in protection
    val shiftPx = if (burnInProtectionRequired) {
        when (ambientTick and 3) {
            1 -> IntOffset(4, 3)
            2 -> IntOffset(-4, 3)
            3 -> IntOffset(0, -4)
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
                val radius = size.minDimension / 2f - 10f

                drawCircle(
                    color = Color(0xFF3A3A3A),
                    radius = radius,
                    center = center,
                    style = Stroke(width = 1.5f),
                )

                // North-up reference tick + 'N' at 12 o'clock (compass sensor is off in ambient mode)
                drawLine(
                    color = Color(0xFF7A7A7A),
                    start = Offset(center.x, center.y - radius - 3f),
                    end = Offset(center.x, center.y - radius + 5f),
                    strokeWidth = 2f,
                )
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText("N", center.x, center.y - radius + 21f, northPaint)
                }

                if (pointerBearing != null) {
                    rotate(degrees = pointerBearing, pivot = center) {
                        val pointer = Path().apply {
                            moveTo(center.x, center.y - radius + 4f)
                            lineTo(center.x + 8f, center.y - radius + 20f)
                            lineTo(center.x - 8f, center.y - radius + 20f)
                            close()
                        }
                        drawPath(
                            pointer,
                            color = if (isStreetGuidance) Color(0xFF38BDF8) else Color(0xFFB89640),
                            style = Stroke(width = 2f),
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
                        String.format(Locale.US, "%.1f km", meters / 1000.0)
                    } else {
                        "$meters m"
                    }
                    val prefix = if (isStreetGuidance) "→" else "?"
                    Text(
                        text = "$prefix  $distLabel",
                        color = if (isStreetGuidance) Color(0xFF7DD3FC) else Color(0xFFC8A951),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (pointerBearing != null) {
                        Text(
                            text = "N-UP · ${bearingToCardinal(pointerBearing)}",
                            color = Color(0xFF8A8A8A),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    Text(
                        text = "All found",
                        color = Color(0xFF9CA3AF),
                        fontSize = 16.sp,
                    )
                }
                Text(
                    text = "${state.discoveredCount} / ${state.totalPoiCount}",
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

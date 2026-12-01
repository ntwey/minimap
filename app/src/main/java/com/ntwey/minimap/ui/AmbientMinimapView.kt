package com.ntwey.minimap.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.roundToInt

/**
 * Ultra-low-power Always-On Display (Ambient Mode) screen for the Pixel Watch 3 LTPO OLED panel.
 * Keeps >95% of pixels pure `#000000` while still pointing you toward the nearest undiscovered `?`.
 */
@Composable
fun AmbientMinimapView(
    state: MinimapUiState,
    modifier: Modifier = Modifier,
) {
    val activeRoute = state.activeRoute
    val nearest = state.nearestUndiscovered
    val pointerBearing = state.nextStepBearingDegrees ?: nearest?.let { (poi, _) ->
        MercatorMath.bearingDegrees(state.lat, state.lon, poi.lat, poi.lon)
    }
    val distanceMeters = activeRoute?.totalDistanceMeters ?: nearest?.second
    val isStreetGuidance = activeRoute != null

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f - 6f

            drawCircle(
                color = Color(0xFF3A3A3A),
                radius = radius,
                center = center,
                style = Stroke(width = 1.5f),
            )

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
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            if (distanceMeters != null) {
                val meters = distanceMeters.roundToInt()
                val distLabel = if (meters >= 1000) {
                    "%.1f km".format(meters / 1000.0)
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

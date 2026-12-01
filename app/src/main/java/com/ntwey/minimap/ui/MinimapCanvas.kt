package com.ntwey.minimap.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private val WitcherGold = Color(0xFFE8B949)
private val DiscoveredTeal = Color(0xFF5EEAD4)
private val RingStroke = Color(0xFF1F2937)
private val FallbackLand = Color(0xFF0E141B)
private val FallbackGrid = Color(0xFF223040)
private val PlayerCone = Color(0x33E8B949)

private const val FOG_REVEAL_RADIUS_METERS = 50.0

/**
 * Circular OLED Witcher-style minimap renderer:
 * 1. Base `#000000` (true black -> OLED pixels off in unvisited fog).
 * 2. Offscreen masked layer: soft radial fog-of-war clearings combined with `SrcIn`/`SrcAtop`
 *    so offline `.mbtiles` only appear inside explored areas.
 * 3. Unmasked HUD overlay: gold `?` sightseeing markers, off-screen rim chevrons, bezel ring & player arrow.
 * 4. Pixel Watch 3 rotating crown zoom via `onRotaryScrollEvent`.
 */
@Composable
fun MinimapCanvas(
    state: MinimapUiState,
    tileReader: MBTilesReader?,
    onCrownZoomDelta: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val questionPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E8B949")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 26f
            setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
        }
    }

    val northPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E8B949")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 18f
        }
    }

    val mapRotationDeg = if (state.headingUp) -state.azimuthDegrees else 0f
    val arrowRotationDeg = if (state.headingUp) 0f else state.azimuthDegrees

    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onRotaryScrollEvent { event ->
                val delta = (-event.verticalScrollPixels / 140f).coerceIn(-0.55f, 0.55f)
                if (delta != 0f) {
                    onCrownZoomDelta(delta)
                }
                true
            },
    ) {
        // Pass 1: Offscreen fog-masked map layer (unvisited pixels stay transparent -> pure OLED black)
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val zoomD = state.zoom.toDouble()
            val playerWorld = MercatorMath.latLonToWorldPixel(state.lat, state.lon, zoomD)
            val mpp = MercatorMath.metersPerPixel(state.lat, zoomD)
            // Scale fog clearing proportionally to real-world meters:
            // fills field of view when zoomed in (Z18-19) and shrinks to true tiny trail on pure black when zoomed out.
            val revealRadiusPx = (FOG_REVEAL_RADIUS_METERS / mpp)
                .toFloat()
                .coerceIn(2f, size.minDimension * 0.62f)

            rotate(degrees = mapRotationDeg, pivot = center) {
                // Step A: Build feathered fog-clearing alpha mask (current position + all visited cells)
                drawRevealCircle(center, revealRadiusPx)
                for (cell in state.visibleFogCells) {
                    val world = MercatorMath.fogCellToWorldPixel(cell.gx, cell.gy, zoomD)
                    val sx = center.x + (world.x - playerWorld.x).toFloat()
                    val sy = center.y + (world.y - playerWorld.y).toFloat()
                    if (sx >= -revealRadiusPx && sx <= size.width + revealRadiusPx &&
                        sy >= -revealRadiusPx && sy <= size.height + revealRadiusPx
                    ) {
                        drawRevealCircle(Offset(sx, sy), revealRadiusPx)
                    }
                }

                // Step B: Fill revealed area with dark land base using SrcIn (preserves soft fog alpha)
                drawRect(color = FallbackLand, blendMode = BlendMode.SrcIn)

                // Step C: Composite offline .mbtiles (or blueprint fallback grid) inside the mask via SrcAtop
                if (tileReader != null) {
                    drawOfflineTiles(
                        reader = tileReader,
                        zoom = zoomD,
                        playerWorld = playerWorld,
                        center = center,
                    )
                } else {
                    drawFallbackGrid(playerWorld = playerWorld, center = center)
                }
            }
        }

        // Pass 2: Unmasked Witcher HUD overlay (always visible through fog of war)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f
            val zoomD = state.zoom.toDouble()
            val playerWorld = MercatorMath.latLonToWorldPixel(state.lat, state.lon, zoomD)
            val rotRad = Math.toRadians(mapRotationDeg.toDouble())
            val cosR = cos(rotRad).toFloat()
            val sinR = sin(rotRad).toFloat()

            // Subtle distance ring + outer bezel ring
            drawCircle(
                color = RingStroke,
                radius = radius * 0.56f,
                center = center,
                style = Stroke(width = 1.2f),
            )
            drawCircle(
                color = RingStroke,
                radius = radius - 3f,
                center = center,
                style = Stroke(width = 2.5f),
            )

            // Cardinal North marker around the rim
            val northAngleRad = Math.toRadians((mapRotationDeg - 90f).toDouble())
            val northPos = Offset(
                x = center.x + cos(northAngleRad).toFloat() * (radius - 16f),
                y = center.y + sin(northAngleRad).toFloat() * (radius - 16f),
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText("N", northPos.x, northPos.y + 6f, northPaint)
            }

            // Collect off-screen undiscovered POIs to draw edge chevrons toward the closest 2
            val offscreenUndiscovered = mutableListOf<Pair<Double, Float>>()

            for (poi in state.pois) {
                val poiWorld = MercatorMath.latLonToWorldPixel(poi.lat, poi.lon, zoomD)
                val dx = (poiWorld.x - playerWorld.x).toFloat()
                val dy = (poiWorld.y - playerWorld.y).toFloat()

                // Apply map rotation around center
                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                val distPx = hypot(rx, ry)
                val screenPos = Offset(center.x + rx, center.y + ry)

                if (distPx <= radius - 18f) {
                    if (poi.discovered) {
                        drawDiscoveredMarker(screenPos)
                    } else {
                        drawUndiscoveredQuestionMark(screenPos, questionPaint)
                    }
                } else if (!poi.discovered) {
                    val angle = atan2(ry, rx)
                    offscreenUndiscovered.add(distPx.toDouble() to angle)
                }
            }

            // Witcher-style gold edge chevrons pointing to the 2 closest off-screen '?' landmarks
            offscreenUndiscovered
                .sortedBy { it.first }
                .take(2)
                .forEach { (_, angleRad) ->
                    drawRimChevron(center = center, rimRadius = radius - 10f, angleRad = angleRad)
                }

            // Player vision cone + directional navigation arrow
            rotate(degrees = arrowRotationDeg, pivot = center) {
                drawPlayerArrow(center)
            }
        }
    }
}

private fun DrawScope.drawRevealCircle(center: Offset, radiusPx: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0.0f to Color.White,
                0.68f to Color.White,
                1.0f to Color.Transparent,
            ),
            center = center,
            radius = radiusPx,
        ),
        radius = radiusPx,
        center = center,
        blendMode = BlendMode.SrcOver,
    )
}

private fun DrawScope.drawOfflineTiles(
    reader: MBTilesReader,
    zoom: Double,
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
) {
    val tileZoom = floor(zoom).toInt().coerceIn(reader.metadata.minZoom, reader.metadata.maxZoom)
    val scaleFactor = 2.0.pow(zoom - tileZoom)
    val scaledTilePx = MercatorMath.TILE_SIZE * scaleFactor
    val maxTileIndex = (1 shl tileZoom) - 1

    // Cover full rotated watch diagonal
    val halfDiag = hypot(size.width.toDouble(), size.height.toDouble()) / 2.0
    val minTileX = floor((playerWorld.x - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileX = ceil((playerWorld.x + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val minTileY = floor((playerWorld.y - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileY = ceil((playerWorld.y + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)

    val drawSize = ceil(scaledTilePx).toInt() + 1
    for (tx in minTileX..maxTileX) {
        for (ty in minTileY..maxTileY) {
            val bitmap = reader.getTile(tileZoom, tx, ty) ?: continue
            val left = (center.x + tx * scaledTilePx - playerWorld.x).roundToInt()
            val top = (center.y + ty * scaledTilePx - playerWorld.y).roundToInt()
            drawImage(
                image = bitmap.asImageBitmap(),
                dstOffset = IntOffset(left, top),
                dstSize = IntSize(drawSize, drawSize),
                blendMode = BlendMode.SrcAtop,
                filterQuality = FilterQuality.Medium,
            )
        }
    }
}

private fun DrawScope.drawFallbackGrid(
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
) {
    val spacing = 48f
    val offsetX = (-(playerWorld.x % spacing)).toFloat()
    val offsetY = (-(playerWorld.y % spacing)).toFloat()
    val halfDiag = hypot(size.width, size.height) / 2f

    var x = center.x + offsetX - halfDiag
    while (x <= center.x + halfDiag) {
        drawLine(
            color = FallbackGrid,
            start = Offset(x, center.y - halfDiag),
            end = Offset(x, center.y + halfDiag),
            strokeWidth = 1.5f,
            blendMode = BlendMode.SrcAtop,
        )
        x += spacing
    }
    var y = center.y + offsetY - halfDiag
    while (y <= center.y + halfDiag) {
        drawLine(
            color = FallbackGrid,
            start = Offset(center.x - halfDiag, y),
            end = Offset(center.x + halfDiag, y),
            strokeWidth = 1.5f,
            blendMode = BlendMode.SrcAtop,
        )
        y += spacing
    }
}

private fun DrawScope.drawUndiscoveredQuestionMark(pos: Offset, paint: Paint) {
    drawCircle(color = Color(0xCC000000), radius = 13f, center = pos)
    drawCircle(
        color = WitcherGold.copy(alpha = 0.65f),
        radius = 13f,
        center = pos,
        style = Stroke(width = 1.5f),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + 9f, paint)
    }
}

private fun DrawScope.drawDiscoveredMarker(pos: Offset) {
    val r = 7f
    val diamond = Path().apply {
        moveTo(pos.x, pos.y - r)
        lineTo(pos.x + r, pos.y)
        lineTo(pos.x, pos.y + r)
        lineTo(pos.x - r, pos.y)
        close()
    }
    drawPath(diamond, color = DiscoveredTeal)
    drawPath(diamond, color = Color.Black, style = Stroke(width = 1.5f))
}

private fun DrawScope.drawRimChevron(center: Offset, rimRadius: Float, angleRad: Float) {
    val tip = Offset(
        center.x + cos(angleRad) * (rimRadius + 4f),
        center.y + sin(angleRad) * (rimRadius + 4f),
    )
    val left = Offset(
        center.x + cos(angleRad - 0.06f) * (rimRadius - 7f),
        center.y + sin(angleRad - 0.06f) * (rimRadius - 7f),
    )
    val right = Offset(
        center.x + cos(angleRad + 0.06f) * (rimRadius - 7f),
        center.y + sin(angleRad + 0.06f) * (rimRadius - 7f),
    )
    val chevron = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(left.x, left.y)
        lineTo(right.x, right.y)
        close()
    }
    drawPath(chevron, color = WitcherGold)
}

private fun DrawScope.drawPlayerArrow(center: Offset) {
    // Subtle directional vision cone
    val cone = Path().apply {
        moveTo(center.x, center.y)
        lineTo(center.x - 18f, center.y - 38f)
        lineTo(center.x + 18f, center.y - 38f)
        close()
    }
    drawPath(cone, color = PlayerCone)

    // Crisp gold navigation arrow
    val arrow = Path().apply {
        moveTo(center.x, center.y - 13f)
        lineTo(center.x + 9f, center.y + 10f)
        lineTo(center.x, center.y + 5f)
        lineTo(center.x - 9f, center.y + 10f)
        close()
    }
    drawPath(arrow, color = Color.Black, style = Stroke(width = 3.5f))
    drawPath(arrow, color = WitcherGold)
}

package com.ntwey.minimap.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogConfig
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private val WitcherGold = Color(0xFFE8B949)
private val RouteBreadcrumb = Color(0xFFFFF4D2)
private val RouteGlow = Color(0x55E8B949)
private val GuidanceCyan = Color(0xFF38BDF8)
private val DiscoveredTeal = Color(0xFF5EEAD4)
private val RingStroke = Color(0xFF1F2937)
private val FallbackLand = Color(0xFF0E141B)
private val FallbackGrid = Color(0xFF223040)
private val PlayerCone = Color(0x33E8B949)

private const val POI_TAP_RADIUS_PX = 44f

/**
 * Circular OLED Witcher-style minimap renderer:
 * 1. Base `#000000` (true black -> OLED pixels off in unvisited fog).
 * 2. Skippable offscreen masked layer rotated purely on the GPU via `graphicsLayer`:
 *    soft radial fog-of-war clearings combined with `SrcIn`/`SrcAtop` so offline `.mbtiles`
 *    (decoded asynchronously off the UI thread) only appear inside explored areas.
 * 3. Unmasked HUD overlay: Witcher dotted street breadcrumb route toward the interested `?`,
 *    next-street guidance chevron, gold `?` markers (tap any `?` to mark interested),
 *    off-screen rim chevrons, bezel ring & player arrow.
 */
@Composable
fun MinimapCanvas(
    state: MinimapUiState,
    tileReader: MBTilesReader?,
    onPoiTap: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestState by rememberUpdatedState(state)
    val latestOnPoiTap by rememberUpdatedState(onPoiTap)

    val questionPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E8B949")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 26f
            setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
        }
    }

    val interestedQuestionPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#FFFBEB")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 28f
            setShadowLayer(5f, 0f, 0f, android.graphics.Color.BLACK)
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
    val latestMapRotationDeg by rememberUpdatedState(mapRotationDeg)

    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures { tapOffset ->
                    val s = latestState
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val zoomD = s.zoom.toDouble()
                    val playerWorld = MercatorMath.latLonToWorldPixel(s.lat, s.lon, zoomD)
                    val rotDeg = if (s.headingUp) -s.azimuthDegrees else 0f
                    val rotRad = Math.toRadians(rotDeg.toDouble())
                    val cosR = cos(rotRad).toFloat()
                    val sinR = sin(rotRad).toFloat()

                    var hitId: String? = null
                    var bestDist = POI_TAP_RADIUS_PX
                    for (poi in s.pois) {
                        if (poi.discovered) continue
                        val poiWorld = MercatorMath.latLonToWorldPixel(poi.lat, poi.lon, zoomD)
                        val dx = (poiWorld.x - playerWorld.x).toFloat()
                        val dy = (poiWorld.y - playerWorld.y).toFloat()
                        val screenPos = Offset(
                            center.x + (dx * cosR - dy * sinR),
                            center.y + (dx * sinR + dy * cosR),
                        )
                        val dist = hypot(tapOffset.x - screenPos.x, tapOffset.y - screenPos.y)
                        if (dist < bestDist) {
                            bestDist = dist
                            hitId = poi.id
                        }
                    }
                    if (hitId != null) {
                        latestOnPoiTap(hitId)
                    }
                }
            },
    ) {
        // Pass 1: Offscreen fog-masked map layer — skips recomposition & redraw on compass-only ticks!
        FogMaskedMapLayer(
            lat = state.lat,
            lon = state.lon,
            zoom = state.zoom,
            visibleFogCells = state.visibleFogCells,
            tileReader = tileReader,
            rotationZProvider = { latestMapRotationDeg },
        )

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

            // Witcher-style dotted street walking trail to the marked Interested '?' POI
            state.activeRoute?.let { route ->
                drawWalkingBreadcrumbs(
                    route = route,
                    zoom = zoomD,
                    playerWorld = playerWorld,
                    center = center,
                    cosR = cosR,
                    sinR = sinR,
                )
            }

            // Cardinal North marker around the rim
            val northAngleRad = Math.toRadians((mapRotationDeg - 90f).toDouble())
            val northPos = Offset(
                x = center.x + cos(northAngleRad).toFloat() * (radius - 16f),
                y = center.y + sin(northAngleRad).toFloat() * (radius - 16f),
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText("N", northPos.x, northPos.y + 6f, northPaint)
            }

            // Collect off-screen undiscovered POIs to draw edge chevrons
            val offscreenUndiscovered = mutableListOf<Triple<Double, Float, Boolean>>()

            for (poi in state.pois) {
                val poiWorld = MercatorMath.latLonToWorldPixel(poi.lat, poi.lon, zoomD)
                val dx = (poiWorld.x - playerWorld.x).toFloat()
                val dy = (poiWorld.y - playerWorld.y).toFloat()

                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                val distPx = hypot(rx, ry)
                val screenPos = Offset(center.x + rx, center.y + ry)
                val isInterested = poi.id == state.interestedPoiId && !poi.discovered

                if (distPx <= radius - 18f) {
                    when {
                        poi.discovered -> drawDiscoveredMarker(screenPos)
                        isInterested -> drawInterestedQuestionMark(screenPos, interestedQuestionPaint)
                        else -> drawUndiscoveredQuestionMark(screenPos, questionPaint)
                    }
                } else if (!poi.discovered) {
                    val angle = atan2(ry, rx)
                    offscreenUndiscovered.add(Triple(distPx.toDouble(), angle, isInterested))
                }
            }

            // Draw rim chevrons: always prioritize the Interested '?' if off-screen, plus closest 2
            val sortedOffscreen = offscreenUndiscovered.sortedWith(
                compareByDescending<Triple<Double, Float, Boolean>> { it.third }
                    .thenBy { it.first }
            )
            sortedOffscreen.take(2).forEach { (_, angleRad, isInterested) ->
                drawRimChevron(
                    center = center,
                    rimRadius = radius - 10f,
                    angleRad = angleRad,
                    highlighted = isInterested,
                )
            }

            // Next-street walking direction pointer right around the player (shows immediate turn!)
            state.nextStepBearingDegrees?.let { stepBearing ->
                val screenStepAngle = stepBearing + mapRotationDeg
                rotate(degrees = screenStepAngle, pivot = center) {
                    drawNextStepPointer(center)
                }
            }

            // Player vision cone + directional navigation arrow
            rotate(degrees = arrowRotationDeg, pivot = center) {
                drawPlayerArrow(center)
            }
        }
    }
}

private fun DrawScope.drawWalkingBreadcrumbs(
    route: WalkRoute,
    zoom: Double,
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
    cosR: Float,
    sinR: Float,
) {
    if (route.points.size < 2) return

    val screenPts = route.points.map { pt ->
        val world = MercatorMath.latLonToWorldPixel(pt.lat, pt.lon, zoom)
        val dx = (world.x - playerWorld.x).toFloat()
        val dy = (world.y - playerWorld.y).toFloat()
        Offset(
            center.x + (dx * cosR - dy * sinR),
            center.y + (dx * sinR + dy * cosR),
        )
    }

    // Subtle glowing route path along streets
    val path = Path().apply {
        moveTo(screenPts.first().x, screenPts.first().y)
        for (i in 1 until screenPts.size) {
            lineTo(screenPts[i].x, screenPts[i].y)
        }
    }
    drawPath(
        path = path,
        color = if (route.isStreetRouted) RouteGlow else Color(0x3394A3B8),
        style = Stroke(
            width = if (route.isStreetRouted) 7f else 3f,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )

    // Evenly-spaced Witcher-style breadcrumb dots along the walking route
    val dotSpacing = if (route.isStreetRouted) 13f else 18f
    val dotRadius = if (route.isStreetRouted) 3.1f else 2.4f
    val dotColor = if (route.isStreetRouted) RouteBreadcrumb else WitcherGold.copy(alpha = 0.7f)

    var carry = dotSpacing // Start first dot slightly ahead of the player arrow
    for (i in 1 until screenPts.size) {
        val a = screenPts[i - 1]
        val b = screenPts[i]
        val segLen = hypot(b.x - a.x, b.y - a.y)
        if (segLen < 0.5f) continue

        var distAlong = carry
        while (distAlong <= segLen) {
            val t = distAlong / segLen
            val px = a.x + (b.x - a.x) * t
            val py = a.y + (b.y - a.y) * t
            if (px >= -10f && px <= size.width + 10f && py >= -10f && py <= size.height + 10f) {
                drawCircle(color = Color.Black, radius = dotRadius + 1.2f, center = Offset(px, py))
                drawCircle(color = dotColor, radius = dotRadius, center = Offset(px, py))
            }
            distAlong += dotSpacing
        }
        carry = distAlong - segLen
    }
}

private fun DrawScope.drawNextStepPointer(center: Offset) {
    // Crisp sky-blue street-turn chevron orbiting just ahead of the player arrow
    val tipY = center.y - 28f
    val pointer = Path().apply {
        moveTo(center.x, tipY - 7f)
        lineTo(center.x + 6f, tipY + 4f)
        lineTo(center.x, tipY + 1f)
        lineTo(center.x - 6f, tipY + 4f)
        close()
    }
    drawPath(pointer, color = Color.Black, style = Stroke(width = 3f))
    drawPath(pointer, color = GuidanceCyan)
}

private class BrushCache {
    var radiusPx: Int = -1
    var brush: Brush? = null
}

@Composable
private fun FogMaskedMapLayer(
    lat: Double,
    lon: Double,
    zoom: Float,
    visibleFogCells: List<VisitedCellEntity>,
    tileReader: MBTilesReader?,
    rotationZProvider: () -> Float,
) {
    var tileVersion by remember(tileReader) { mutableIntStateOf(0) }
    val onTileLoaded: () -> Unit = remember(tileReader) { { tileVersion += 1 } }

    // Cache a single centered radial gradient shader keyed by integer radius to avoid per-cell GC churn
    val brushCache = remember { BrushCache() }

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                rotationZ = rotationZProvider()
            },
    ) {
        // Subscribe this Draw pass to async tile decode completions
        @Suppress("UNUSED_VARIABLE")
        val triggerRedraw = tileVersion

        val center = Offset(size.width / 2f, size.height / 2f)
        val zoomD = zoom.toDouble()
        val playerWorld = MercatorMath.latLonToWorldPixel(lat, lon, zoomD)
        val mpp = MercatorMath.metersPerPixel(lat, zoomD)
        val revealRadiusPx = (FogConfig.REVEAL_RADIUS_METERS / mpp)
            .toFloat()
            .coerceIn(2f, size.minDimension * 1.5f)

        val radiusKey = revealRadiusPx.roundToInt().coerceAtLeast(2)
        val revealBrush = if (brushCache.radiusPx == radiusKey && brushCache.brush != null) {
            brushCache.brush!!
        } else {
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color.White,
                    0.68f to Color.White,
                    1.0f to Color.Transparent,
                ),
                center = Offset.Zero,
                radius = revealRadiusPx,
            ).also {
                brushCache.radiusPx = radiusKey
                brushCache.brush = it
            }
        }

        // Step A: Build feathered fog-clearing alpha mask (current position + all visited cells)
        drawRevealCircle(center, revealRadiusPx, revealBrush)
        for (cell in visibleFogCells) {
            val world = MercatorMath.fogCellToWorldPixel(cell.gx, cell.gy, zoomD)
            val sx = center.x + (world.x - playerWorld.x).toFloat()
            val sy = center.y + (world.y - playerWorld.y).toFloat()
            if (sx >= -revealRadiusPx && sx <= size.width + revealRadiusPx &&
                sy >= -revealRadiusPx && sy <= size.height + revealRadiusPx
            ) {
                drawRevealCircle(Offset(sx, sy), revealRadiusPx, revealBrush)
            }
        }

        // Step B: Fill revealed area with dark land base using SrcIn (preserves soft fog alpha)
        drawRect(color = FallbackLand, blendMode = BlendMode.SrcIn)

        // Step C: Composite cached offline .mbtiles (non-blocking) or blueprint grid when out of bounds
        val tileResult = if (tileReader != null) {
            drawOfflineTilesAsync(
                reader = tileReader,
                zoom = zoomD,
                playerWorld = playerWorld,
                center = center,
                onTileLoaded = onTileLoaded,
            )
        } else {
            TileDrawResult(drawn = 0, pending = 0)
        }
        if (tileResult.drawn == 0 && tileResult.pending == 0) {
            drawFallbackGrid(playerWorld = playerWorld, center = center)
        }
    }
}

private data class TileDrawResult(val drawn: Int, val pending: Int)

private fun DrawScope.drawRevealCircle(center: Offset, radiusPx: Float, brush: Brush) {
    translate(left = center.x, top = center.y) {
        drawCircle(
            brush = brush,
            radius = radiusPx,
            center = Offset.Zero,
            blendMode = BlendMode.SrcOver,
        )
    }
}

private fun DrawScope.drawOfflineTilesAsync(
    reader: MBTilesReader,
    zoom: Double,
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
    onTileLoaded: () -> Unit,
): TileDrawResult {
    val tileZoom = floor(zoom).toInt().coerceIn(reader.metadata.minZoom, reader.metadata.maxZoom)
    val scaleFactor = 2.0.pow(zoom - tileZoom)
    val scaledTilePx = MercatorMath.TILE_SIZE * scaleFactor
    val maxTileIndex = (1 shl tileZoom) - 1

    val halfDiag = hypot(size.width.toDouble(), size.height.toDouble()) / 2.0
    val minTileX = floor((playerWorld.x - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileX = ceil((playerWorld.x + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val minTileY = floor((playerWorld.y - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileY = ceil((playerWorld.y + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)

    val drawSize = ceil(scaledTilePx).toInt() + 1
    var drawnCount = 0
    var pendingCount = 0

    for (tx in minTileX..maxTileX) {
        for (ty in minTileY..maxTileY) {
            val left = (center.x + tx * scaledTilePx - playerWorld.x).roundToInt()
            val top = (center.y + ty * scaledTilePx - playerWorld.y).roundToInt()

            val cached = reader.getCachedTile(tileZoom, tx, ty)
            if (cached != null) {
                drawImage(
                    image = cached,
                    dstOffset = IntOffset(left, top),
                    dstSize = IntSize(drawSize, drawSize),
                    blendMode = BlendMode.SrcAtop,
                    filterQuality = FilterQuality.Low,
                )
                drawnCount++
                continue
            }

            if (!reader.isKnownMissing(tileZoom, tx, ty)) {
                reader.requestTileAsync(tileZoom, tx, ty, onTileLoaded)
                pendingCount++
            }

            // While target tile decodes (or if missing at this zoom), paint cached parent quadrant
            if (tileZoom > reader.metadata.minZoom) {
                val parentZ = tileZoom - 1
                val parentX = tx shr 1
                val parentY = ty shr 1
                val parentImg = reader.getCachedTile(parentZ, parentX, parentY)
                if (parentImg != null) {
                    val halfW = parentImg.width / 2
                    val halfH = parentImg.height / 2
                    val srcX = (tx and 1) * halfW
                    val srcY = (ty and 1) * halfH
                    drawImage(
                        image = parentImg,
                        srcOffset = IntOffset(srcX, srcY),
                        srcSize = IntSize(halfW, halfH),
                        dstOffset = IntOffset(left, top),
                        dstSize = IntSize(drawSize, drawSize),
                        blendMode = BlendMode.SrcAtop,
                        filterQuality = FilterQuality.Low,
                    )
                    drawnCount++
                } else if (reader.isKnownMissing(tileZoom, tx, ty) && !reader.isKnownMissing(parentZ, parentX, parentY)) {
                    reader.requestTileAsync(parentZ, parentX, parentY, onTileLoaded)
                    pendingCount++
                }
            }
        }
    }
    return TileDrawResult(drawn = drawnCount, pending = pendingCount)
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

private fun DrawScope.drawInterestedQuestionMark(pos: Offset, paint: Paint) {
    drawCircle(color = GuidanceCyan.copy(alpha = 0.28f), radius = 21f, center = pos)
    drawCircle(color = Color(0xE60A0D10), radius = 15f, center = pos)
    drawCircle(
        color = GuidanceCyan,
        radius = 15f,
        center = pos,
        style = Stroke(width = 2.4f),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + 10f, paint)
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

private fun DrawScope.drawRimChevron(
    center: Offset,
    rimRadius: Float,
    angleRad: Float,
    highlighted: Boolean,
) {
    val tip = Offset(
        center.x + cos(angleRad) * (rimRadius + 4f),
        center.y + sin(angleRad) * (rimRadius + 4f),
    )
    val left = Offset(
        center.x + cos(angleRad - 0.065f) * (rimRadius - 8f),
        center.y + sin(angleRad - 0.065f) * (rimRadius - 8f),
    )
    val right = Offset(
        center.x + cos(angleRad + 0.065f) * (rimRadius - 8f),
        center.y + sin(angleRad + 0.065f) * (rimRadius - 8f),
    )
    val chevron = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(left.x, left.y)
        lineTo(right.x, right.y)
        close()
    }
    drawPath(chevron, color = if (highlighted) GuidanceCyan else WitcherGold)
}

private fun DrawScope.drawPlayerArrow(center: Offset) {
    val cone = Path().apply {
        moveTo(center.x, center.y)
        lineTo(center.x - 18f, center.y - 38f)
        lineTo(center.x + 18f, center.y - 38f)
        close()
    }
    drawPath(cone, color = PlayerCone)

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

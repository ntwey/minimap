package com.ntwey.minimap.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogConfig
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

private class BrushCache {
    var radiusPx: Int = -1
    var brush: Brush? = null
}

private data class TileDrawResult(val drawn: Int, val pending: Int)

/**
 * Skippable offscreen fog-of-war masked map layer rotated purely on the GPU via `graphicsLayer`.
 * Drives bounded tile prefetching via `LaunchedEffect` (B5) so the draw pass stays pure read-only.
 */
@Composable
internal fun FogMaskedMapLayer(
    viewLat: Double,
    viewLon: Double,
    playerLat: Double,
    playerLon: Double,
    zoom: Float,
    visibleFogCells: List<VisitedCellEntity>,
    tileReader: MBTilesReader?,
    fallbackGridSpacingPx: Float,
    fallbackGridStrokePx: Float,
    rotationZProvider: () -> Float,
) {
    var tileVersion by remember(tileReader) { mutableIntStateOf(0) }
    var canvasSizePx by remember { mutableStateOf(IntSize.Zero) }

    // B5: Drive bounded viewport tile prefetching from LaunchedEffect (never inside DrawScope!)
    LaunchedEffect(tileReader, viewLat, viewLon, zoom, canvasSizePx) {
        val reader = tileReader ?: return@LaunchedEffect
        if (canvasSizePx.width <= 0 || canvasSizePx.height <= 0) return@LaunchedEffect
        val keys = computeVisibleTileKeys(
            reader = reader,
            viewLat = viewLat,
            viewLon = viewLon,
            zoom = zoom.toDouble(),
            widthPx = canvasSizePx.width.toDouble(),
            heightPx = canvasSizePx.height.toDouble(),
        )
        reader.prefetchViewport(keys) { tileVersion += 1 }
    }

    // Cache a single centered radial gradient shader keyed by integer radius to avoid per-cell GC churn
    val brushCache = remember { BrushCache() }

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { canvasSizePx = it }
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
        val viewWorld = MercatorMath.latLonToWorldPixel(viewLat, viewLon, zoomD)
        val playerWorld = MercatorMath.latLonToWorldPixel(playerLat, playerLon, zoomD)
        val mpp = MercatorMath.metersPerPixel(viewLat, zoomD)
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

        // Step A: Build feathered fog-clearing alpha mask (current player position + visited cells)
        val playerMaskPos = Offset(
            center.x + (playerWorld.x - viewWorld.x).toFloat(),
            center.y + (playerWorld.y - viewWorld.y).toFloat(),
        )
        drawRevealCircle(playerMaskPos, revealRadiusPx, revealBrush)
        for (cell in visibleFogCells) {
            val world = MercatorMath.fogCellToWorldPixel(cell.gx, cell.gy, zoomD)
            val sx = center.x + (world.x - viewWorld.x).toFloat()
            val sy = center.y + (world.y - viewWorld.y).toFloat()
            if (sx >= -revealRadiusPx && sx <= size.width + revealRadiusPx &&
                sy >= -revealRadiusPx && sy <= size.height + revealRadiusPx
            ) {
                drawRevealCircle(Offset(sx, sy), revealRadiusPx, revealBrush)
            }
        }

        // Step B: Fill revealed area with dark land base using SrcIn (preserves soft fog alpha)
        drawRect(color = MinimapColors.FallbackLand, blendMode = BlendMode.SrcIn)

        // Step C: Pure read-only composite of cached offline .mbtiles (zero DrawScope side effects!)
        val tileResult = if (tileReader != null) {
            drawCachedOfflineTiles(
                reader = tileReader,
                zoom = zoomD,
                playerWorld = viewWorld,
                center = center,
            )
        } else {
            TileDrawResult(drawn = 0, pending = 0)
        }
        if (tileResult.drawn == 0 && tileResult.pending == 0) {
            drawFallbackGrid(
                playerWorld = viewWorld,
                center = center,
                spacing = fallbackGridSpacingPx,
                strokeWidth = fallbackGridStrokePx,
            )
        }
    }
}

internal fun computeVisibleTileKeys(
    reader: MBTilesReader,
    viewLat: Double,
    viewLon: Double,
    zoom: Double,
    widthPx: Double,
    heightPx: Double,
): Set<MBTilesReader.TileKey> {
    val tileZoom = floor(zoom).toInt().coerceIn(reader.metadata.minZoom, reader.metadata.maxZoom)
    val scaleFactor = 2.0.pow(zoom - tileZoom)
    val scaledTilePx = MercatorMath.TILE_SIZE * scaleFactor
    val maxTileIndex = (1 shl tileZoom) - 1
    val viewWorld = MercatorMath.latLonToWorldPixel(viewLat, viewLon, zoom)

    val halfDiag = hypot(widthPx, heightPx) / 2.0
    val minTileX = floor((viewWorld.x - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileX = ceil((viewWorld.x + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val minTileY = floor((viewWorld.y - halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)
    val maxTileY = ceil((viewWorld.y + halfDiag) / scaledTilePx).toInt().coerceIn(0, maxTileIndex)

    val keys = LinkedHashSet<MBTilesReader.TileKey>()
    for (tx in minTileX..maxTileX) {
        for (ty in minTileY..maxTileY) {
            if (!reader.isKnownMissing(tileZoom, tx, ty)) {
                keys.add(MBTilesReader.TileKey(tileZoom, tx, ty))
            } else if (tileZoom > reader.metadata.minZoom) {
                val parentZ = tileZoom - 1
                val parentX = tx shr 1
                val parentY = ty shr 1
                if (!reader.isKnownMissing(parentZ, parentX, parentY)) {
                    keys.add(MBTilesReader.TileKey(parentZ, parentX, parentY))
                }
            }
        }
    }
    return keys
}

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

private fun DrawScope.drawCachedOfflineTiles(
    reader: MBTilesReader,
    zoom: Double,
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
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
                }
            }
        }
    }
    return TileDrawResult(drawn = drawnCount, pending = pendingCount)
}

private fun DrawScope.drawFallbackGrid(
    playerWorld: MercatorMath.WorldPixel,
    center: Offset,
    spacing: Float,
    strokeWidth: Float,
) {
    val offsetX = (-(playerWorld.x % spacing)).toFloat()
    val offsetY = (-(playerWorld.y % spacing)).toFloat()
    val halfDiag = hypot(size.width, size.height) / 2f

    var x = center.x + offsetX - halfDiag
    while (x <= center.x + halfDiag) {
        drawLine(
            color = MinimapColors.FallbackGrid,
            start = Offset(x, center.y - halfDiag),
            end = Offset(x, center.y + halfDiag),
            strokeWidth = strokeWidth,
            blendMode = BlendMode.SrcAtop,
        )
        x += spacing
    }
    var y = center.y + offsetY - halfDiag
    while (y <= center.y + halfDiag) {
        drawLine(
            color = MinimapColors.FallbackGrid,
            start = Offset(center.x - halfDiag, y),
            end = Offset(center.x + halfDiag, y),
            strokeWidth = strokeWidth,
            blendMode = BlendMode.SrcAtop,
        )
        y += spacing
    }
}

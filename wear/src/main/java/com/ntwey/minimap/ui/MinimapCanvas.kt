package com.ntwey.minimap.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.Text
import com.ntwey.minimap.R
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/** Zoom threshold at which discovered landmark name labels appear on the map (F5). */
private const val LANDMARK_LABEL_MIN_ZOOM = 18.0f

/**
 * Circular OLED Witcher-style minimap renderer:
 * 1. Base `#000000` (true black -> OLED pixels off in unvisited fog).
 * 2. Skippable offscreen masked layer rotated purely on the GPU via `graphicsLayer`:
 *    soft radial fog-of-war clearings combined with `SrcIn`/`SrcAtop` so offline `.mbtiles`
 *    (decoded asynchronously off the UI thread) only appear inside explored areas.
 * 3. Unmasked HUD overlay: Witcher dotted street breadcrumb route toward the interested `?`,
 *    next-street guidance chevron, gold `?` markers (tap any `?` to mark interested),
 *    discovered category icon badges & zoomed name labels (F5), Scout drag-to-pan + `◎`
 *    re-center (F6), off-screen rim chevrons, bezel completion arc & player arrow.
 */
@Composable
fun MinimapCanvas(
    state: MinimapUiState,
    tileReader: MBTilesReader?,
    onPoiTap: (String) -> Unit,
    modifier: Modifier = Modifier,
    azimuthDegrees: StateFlow<Float> = MutableStateFlow(state.azimuthDegrees),
) {
    val azimuthState = azimuthDegrees.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val questionTextPx = with(density) { 14.sp.toPx() }
    val interestedTextPx = with(density) { 15.sp.toPx() }
    val northTextPx = with(density) { 10.sp.toPx() }
    val categoryGlyphTextPx = with(density) { 10.sp.toPx() }
    val landmarkLabelTextPx = with(density) { 8.5.sp.toPx() }
    val shadowRadiusPx = with(density) { 2.dp.toPx() }

    val hud = remember(density) {
        with(density) {
            HudDrawResources(
                poiTapRadiusPx = 24.dp.toPx(), // 48dp diameter accessible tap target (P5)
                innerRingStrokePx = 0.8.dp.toPx(),
                bezelInsetPx = 1.5.dp.toPx(),
                bezelStrokePx = 1.5.dp.toPx(),
                northRimInsetPx = 9.dp.toPx(),
                northBaselineShiftPx = 3.5.dp.toPx(),
                poiRimMarginPx = 10.dp.toPx(),
                rimChevronInsetPx = 5.5.dp.toPx(),
                rimChevronTipOutPx = 2.2.dp.toPx(),
                rimChevronBaseInPx = 4.5.dp.toPx(),
                undiscoveredRadiusPx = 7.5.dp.toPx(),
                undiscoveredStrokePx = 1.dp.toPx(),
                undiscoveredBaselineShiftPx = 5.sp.toPx(),
                interestedGlowRadiusPx = 12.dp.toPx(),
                interestedRadiusPx = 8.5.dp.toPx(),
                interestedStrokePx = 1.4.dp.toPx(),
                interestedBaselineShiftPx = 5.5.sp.toPx(),
                discoveredBadgeRadiusPx = 6.5.dp.toPx(),
                discoveredGlyphBaselineShiftPx = 3.5.sp.toPx(),
                discoveredLabelOffsetPx = 14.dp.toPx(),
                discoveredStrokePx = 1.1.dp.toPx(),
                routeStreetWidthPx = 4.dp.toPx(),
                routeDirectWidthPx = 1.8.dp.toPx(),
                dotStreetSpacingPx = 7.5.dp.toPx(),
                dotDirectSpacingPx = 10.dp.toPx(),
                dotStreetRadiusPx = 1.8.dp.toPx(),
                dotDirectRadiusPx = 1.4.dp.toPx(),
                dotOutlineExtraPx = 0.7.dp.toPx(),
                nextStepOrbitPx = 16.dp.toPx(),
                nextStepTipPx = 4.dp.toPx(),
                nextStepHalfWidthPx = 3.5.dp.toPx(),
                nextStepBasePx = 2.4.dp.toPx(),
                nextStepNotchPx = 0.6.dp.toPx(),
                nextStepStrokePx = 1.7.dp.toPx(),
                coneHalfWidthPx = 10.dp.toPx(),
                coneLengthPx = 21.dp.toPx(),
                arrowTipPx = 7.5.dp.toPx(),
                arrowHalfWidthPx = 5.dp.toPx(),
                arrowBasePx = 5.8.dp.toPx(),
                arrowNotchPx = 2.8.dp.toPx(),
                arrowStrokePx = 2.dp.toPx(),
                fallbackGridSpacingPx = 26.dp.toPx(),
                fallbackGridStrokePx = 0.9.dp.toPx(),
            )
        }
    }

    // F6: Scout mode camera center (null = locked onto live player position)
    var scoutLat by remember { mutableStateOf<Double?>(null) }
    var scoutLon by remember { mutableStateOf<Double?>(null) }
    val isScouting = scoutLat != null && scoutLon != null
    val viewLat = scoutLat ?: state.lat
    val viewLon = scoutLon ?: state.lon

    val latestState by rememberUpdatedState(state)
    val latestViewLat by rememberUpdatedState(viewLat)
    val latestViewLon by rememberUpdatedState(viewLon)
    val latestOnPoiTap by rememberUpdatedState(onPoiTap)
    val latestTapRadiusPx by rememberUpdatedState(hud.poiTapRadiusPx)

    val questionPaint = remember(questionTextPx, shadowRadiusPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E8B949")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = questionTextPx
            setShadowLayer(shadowRadiusPx, 0f, 0f, android.graphics.Color.BLACK)
        }
    }

    val interestedQuestionPaint = remember(interestedTextPx, shadowRadiusPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#FFFBEB")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = interestedTextPx
            setShadowLayer(shadowRadiusPx, 0f, 0f, android.graphics.Color.BLACK)
        }
    }

    val northPaint = remember(northTextPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E8B949")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = northTextPx
        }
    }

    val categoryGlyphPaint = remember(categoryGlyphTextPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#5EEAD4")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = categoryGlyphTextPx
        }
    }

    val landmarkLabelPaint = remember(landmarkLabelTextPx, shadowRadiusPx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E2E8F0")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textSize = landmarkLabelTextPx
            setShadowLayer(shadowRadiusPx, 0f, 0f, android.graphics.Color.BLACK)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        // Double-tap re-centers immediately from Scout mode (F6)
                        scoutLat = null
                        scoutLon = null
                    },
                    onTap = { tapOffset ->
                        val s = latestState
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val zoomD = s.zoom.toDouble()
                        val viewWorld = MercatorMath.latLonToWorldPixel(latestViewLat, latestViewLon, zoomD)
                        val rotDeg = if (s.headingUp) -azimuthState.value else 0f
                        val rotRad = Math.toRadians(rotDeg.toDouble())
                        val cosR = cos(rotRad).toFloat()
                        val sinR = sin(rotRad).toFloat()

                        var hitId: String? = null
                        var bestDist = latestTapRadiusPx
                        for (poi in s.pois) {
                            if (poi.discovered) continue
                            val poiWorld = MercatorMath.latLonToWorldPixel(poi.lat, poi.lon, zoomD)
                            val dx = (poiWorld.x - viewWorld.x).toFloat()
                            val dy = (poiWorld.y - viewWorld.y).toFloat()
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
                    },
                )
            }
            .pointerInput(Unit) {
                // F6: Drag-to-pan Scout mode (converts screen drag through inverse map rotation)
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    val s = latestState
                    val zoomD = s.zoom.toDouble()
                    val worldPx = MercatorMath.TILE_SIZE * 2.0.pow(zoomD)
                    val curWorld = MercatorMath.latLonToWorldPixel(latestViewLat, latestViewLon, zoomD)

                    val rotDeg = if (s.headingUp) -azimuthState.value else 0f
                    val invRad = Math.toRadians((-rotDeg).toDouble())
                    val cosI = cos(invRad)
                    val sinI = sin(invRad)

                    val worldDx = -(dragAmount.x * cosI - dragAmount.y * sinI)
                    val worldDy = -(dragAmount.x * sinI + dragAmount.y * cosI)
                    val nextNx = ((curWorld.x + worldDx) / worldPx).coerceIn(0.0, 1.0)
                    val nextNy = ((curWorld.y + worldDy) / worldPx).coerceIn(0.0, 1.0)
                    val (nextLat, nextLon) = MercatorMath.normToLatLon(nextNx, nextNy)
                    scoutLat = nextLat
                    scoutLon = nextLon
                }
            },
    ) {
        // Pass 1: Offscreen fog-masked map layer — skips recomposition & redraw on compass-only ticks!
        FogMaskedMapLayer(
            viewLat = viewLat,
            viewLon = viewLon,
            playerLat = state.lat,
            playerLon = state.lon,
            zoom = state.zoom,
            visibleFogCells = state.visibleFogCells,
            tileReader = tileReader,
            fallbackGridSpacingPx = hud.fallbackGridSpacingPx,
            fallbackGridStrokePx = hud.fallbackGridStrokePx,
            rotationZProvider = { if (latestState.headingUp) -azimuthState.value else 0f },
        )

        // Pass 2: Unmasked Witcher HUD overlay (reads azimuthState strictly in DrawScope -> zero recomposition!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val az = azimuthState.value
            val mapRotationDeg = if (state.headingUp) -az else 0f
            val arrowRotationDeg = if (state.headingUp) 0f else az
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f
            val zoomD = state.zoom.toDouble()
            val viewWorld = MercatorMath.latLonToWorldPixel(viewLat, viewLon, zoomD)
            val playerWorld = MercatorMath.latLonToWorldPixel(state.lat, state.lon, zoomD)
            val rotRad = Math.toRadians(mapRotationDeg.toDouble())
            val cosR = cos(rotRad).toFloat()
            val sinR = sin(rotRad).toFloat()

            // Subtle distance ring + outer bezel ring
            drawCircle(
                color = MinimapColors.RingStroke,
                radius = radius * 0.56f,
                center = center,
                style = Stroke(width = hud.innerRingStrokePx),
            )
            val bezelRadius = radius - hud.bezelInsetPx
            drawCircle(
                color = MinimapColors.RingStroke,
                radius = bezelRadius,
                center = center,
                style = Stroke(width = hud.bezelStrokePx),
            )

            // F7: Outer bezel landmark completion arc (sweeps clockwise from 12 o'clock)
            val completion = state.explorationStats.landmarkCompletionFraction
            if (completion > 0f) {
                val arcColor = if (completion >= 0.999f) {
                    MinimapColors.DiscoveredTeal
                } else {
                    MinimapColors.WitcherGold.copy(alpha = 0.78f)
                }
                val topLeft = Offset(center.x - bezelRadius, center.y - bezelRadius)
                val arcSize = Size(bezelRadius * 2f, bezelRadius * 2f)
                drawArc(
                    color = arcColor,
                    startAngle = -90f,
                    sweepAngle = 360f * completion,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = hud.bezelStrokePx * 1.45f, cap = StrokeCap.Round),
                )
            }

            // Witcher-style dotted street walking trail to the marked Interested '?' POI
            state.activeRoute?.let { route ->
                drawWalkingBreadcrumbs(
                    route = route,
                    zoom = zoomD,
                    viewWorld = viewWorld,
                    center = center,
                    cosR = cosR,
                    sinR = sinR,
                    hud = hud,
                )
            }

            // Cardinal North marker around the rim
            val northAngleRad = Math.toRadians((mapRotationDeg - 90f).toDouble())
            val northPos = Offset(
                x = center.x + cos(northAngleRad).toFloat() * (radius - hud.northRimInsetPx),
                y = center.y + sin(northAngleRad).toFloat() * (radius - hud.northRimInsetPx),
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(
                    "N",
                    northPos.x,
                    northPos.y + hud.northBaselineShiftPx,
                    northPaint,
                )
            }

            // Track top-2 off-screen chevrons in primitive locals without allocating lists/Triples (P7)
            var top1Score = Double.POSITIVE_INFINITY
            var top1Angle = 0f
            var top1Interested = false
            var top2Score = Double.POSITIVE_INFINITY
            var top2Angle = 0f
            var top2Interested = false

            val showDiscoveredLabels = state.zoom >= LANDMARK_LABEL_MIN_ZOOM
            val visibleLimit = radius - hud.poiRimMarginPx
            for (poi in state.pois) {
                val poiWorld = MercatorMath.latLonToWorldPixel(poi.lat, poi.lon, zoomD)
                val dx = (poiWorld.x - viewWorld.x).toFloat()
                val dy = (poiWorld.y - viewWorld.y).toFloat()

                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                val distPx = hypot(rx, ry)
                val screenPos = Offset(center.x + rx, center.y + ry)
                val isInterested = poi.id == state.interestedPoiId &&
                    (state.allowDiscoveredTarget || !poi.discovered)

                if (distPx <= visibleLimit) {
                    when {
                        poi.discovered -> {
                            if (isInterested) {
                                drawCircle(
                                    color = MinimapColors.GuidanceCyan.copy(alpha = 0.30f),
                                    radius = hud.interestedGlowRadiusPx,
                                    center = screenPos,
                                )
                            }
                            // F5: Category icon badge + zoomed-in name label for discovered landmarks
                            drawDiscoveredCategoryBadge(
                                pos = screenPos,
                                category = poi.category,
                                label = if (showDiscoveredLabels) poi.name else null,
                                glyphPaint = categoryGlyphPaint,
                                labelPaint = landmarkLabelPaint,
                                hud = hud,
                            )
                        }
                        isInterested -> drawInterestedQuestionMark(screenPos, interestedQuestionPaint, hud)
                        else -> drawUndiscoveredQuestionMark(screenPos, questionPaint, hud)
                    }
                } else if (!poi.discovered || isInterested) {
                    val angle = atan2(ry, rx)
                    // Interested POI always sorts ahead of non-interested POIs
                    val score = if (isInterested) -1e12 + distPx.toDouble() else distPx.toDouble()
                    if (score < top1Score) {
                        top2Score = top1Score
                        top2Angle = top1Angle
                        top2Interested = top1Interested
                        top1Score = score
                        top1Angle = angle
                        top1Interested = isInterested
                    } else if (score < top2Score) {
                        top2Score = score
                        top2Angle = angle
                        top2Interested = isInterested
                    }
                }
            }

            val rimRadius = radius - hud.rimChevronInsetPx
            if (top1Score.isFinite()) {
                drawRimChevron(center, rimRadius, top1Angle, top1Interested, hud)
            }
            if (top2Score.isFinite()) {
                drawRimChevron(center, rimRadius, top2Angle, top2Interested, hud)
            }

            // Player screen position (center normally, projected offset while in Scout mode)
            val playerDx = (playerWorld.x - viewWorld.x).toFloat()
            val playerDy = (playerWorld.y - viewWorld.y).toFloat()
            val playerScreenPos = Offset(
                center.x + (playerDx * cosR - playerDy * sinR),
                center.y + (playerDx * sinR + playerDy * cosR),
            )

            // Next-street walking direction pointer right around the player (shows immediate turn!)
            state.nextStepBearingDegrees?.let { stepBearing ->
                val screenStepAngle = stepBearing + mapRotationDeg
                rotate(degrees = screenStepAngle, pivot = playerScreenPos) {
                    drawNextStepPointer(playerScreenPos, hud)
                }
            }

            // Player vision cone + directional navigation arrow
            rotate(degrees = arrowRotationDeg, pivot = playerScreenPos) {
                drawPlayerArrow(playerScreenPos, hud)
            }
        }

        // F6: Floating '◎' re-center button when scouting away from live GPS position
        if (isScouting) {
            val recenterDesc = stringResource(R.string.cd_scout_recenter)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 6.dp)
                    .defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = recenterDesc
                    }
                    .clickable {
                        scoutLat = null
                        scoutLon = null
                    },
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MinimapColors.WitcherGold)
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = stringResource(R.string.scout_recenter_symbol),
                        color = Color.Black,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

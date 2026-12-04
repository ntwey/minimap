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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.Text
import com.ntwey.minimap.R
import com.ntwey.minimap.data.db.VisitedCellEntity
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.tiles.MBTilesReader
import com.ntwey.minimap.data.tiles.MercatorMath
import com.ntwey.minimap.location.FogConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

/** Zoom threshold at which discovered landmark name labels appear on the map (F5). */
private const val LANDMARK_LABEL_MIN_ZOOM = 18.0f

/**
 * Density-converted HUD dimensions & reusable scratch [Path] objects so the 60 Hz Canvas pass
 * respects 41mm/45mm watch densities & font scaling (fixes P5, P6) with zero per-frame allocations (fixes P7).
 */
private class HudDrawResources(
    val poiTapRadiusPx: Float,
    val innerRingStrokePx: Float,
    val bezelInsetPx: Float,
    val bezelStrokePx: Float,
    val northRimInsetPx: Float,
    val northBaselineShiftPx: Float,
    val poiRimMarginPx: Float,
    val rimChevronInsetPx: Float,
    val rimChevronTipOutPx: Float,
    val rimChevronBaseInPx: Float,
    val undiscoveredRadiusPx: Float,
    val undiscoveredStrokePx: Float,
    val undiscoveredBaselineShiftPx: Float,
    val interestedGlowRadiusPx: Float,
    val interestedRadiusPx: Float,
    val interestedStrokePx: Float,
    val interestedBaselineShiftPx: Float,
    val discoveredBadgeRadiusPx: Float,
    val discoveredGlyphBaselineShiftPx: Float,
    val discoveredLabelOffsetPx: Float,
    val discoveredStrokePx: Float,
    val routeStreetWidthPx: Float,
    val routeDirectWidthPx: Float,
    val dotStreetSpacingPx: Float,
    val dotDirectSpacingPx: Float,
    val dotStreetRadiusPx: Float,
    val dotDirectRadiusPx: Float,
    val dotOutlineExtraPx: Float,
    val nextStepOrbitPx: Float,
    val nextStepTipPx: Float,
    val nextStepHalfWidthPx: Float,
    val nextStepBasePx: Float,
    val nextStepNotchPx: Float,
    val nextStepStrokePx: Float,
    val coneHalfWidthPx: Float,
    val coneLengthPx: Float,
    val arrowTipPx: Float,
    val arrowHalfWidthPx: Float,
    val arrowBasePx: Float,
    val arrowNotchPx: Float,
    val arrowStrokePx: Float,
    val fallbackGridSpacingPx: Float,
    val fallbackGridStrokePx: Float,
) {
    val routePath = Path()
    val nextStepPath = Path()
    val chevronPath = Path()
    val conePath = Path()
    val arrowPath = Path()
}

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
    azimuthDegrees: StateFlow<Float> = MutableStateFlow(state.azimuthDegrees),
    onPoiTap: (String) -> Unit,
    modifier: Modifier = Modifier,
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
                color = RingStroke,
                radius = radius * 0.56f,
                center = center,
                style = Stroke(width = hud.innerRingStrokePx),
            )
            val bezelRadius = radius - hud.bezelInsetPx
            drawCircle(
                color = RingStroke,
                radius = bezelRadius,
                center = center,
                style = Stroke(width = hud.bezelStrokePx),
            )

            // F7: Outer bezel landmark completion arc (sweeps clockwise from 12 o'clock)
            val completion = state.explorationStats.landmarkCompletionFraction
            if (completion > 0f) {
                val arcColor = if (completion >= 0.999f) DiscoveredTeal else WitcherGold.copy(alpha = 0.78f)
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
                                    color = GuidanceCyan.copy(alpha = 0.30f),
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
                        .background(WitcherGold)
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

private fun DrawScope.drawWalkingBreadcrumbs(
    route: WalkRoute,
    zoom: Double,
    viewWorld: MercatorMath.WorldPixel,
    center: Offset,
    cosR: Float,
    sinR: Float,
    hud: HudDrawResources,
) {
    val pts = route.points
    if (pts.size < 2) return

    fun projectPoint(lat: Double, lon: Double): Offset {
        val world = MercatorMath.latLonToWorldPixel(lat, lon, zoom)
        val dx = (world.x - viewWorld.x).toFloat()
        val dy = (world.y - viewWorld.y).toFloat()
        return Offset(
            center.x + (dx * cosR - dy * sinR),
            center.y + (dx * sinR + dy * cosR),
        )
    }

    val first = projectPoint(pts[0].lat, pts[0].lon)
    val path = hud.routePath
    path.reset()
    path.moveTo(first.x, first.y)
    for (i in 1 until pts.size) {
        val p = projectPoint(pts[i].lat, pts[i].lon)
        path.lineTo(p.x, p.y)
    }
    drawPath(
        path = path,
        color = if (route.isStreetRouted) RouteGlow else Color(0x3394A3B8),
        style = Stroke(
            width = if (route.isStreetRouted) hud.routeStreetWidthPx else hud.routeDirectWidthPx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )

    // Evenly-spaced Witcher-style breadcrumb dots streamed without intermediate List allocation (P7)
    val dotSpacing = if (route.isStreetRouted) hud.dotStreetSpacingPx else hud.dotDirectSpacingPx
    val dotRadius = if (route.isStreetRouted) hud.dotStreetRadiusPx else hud.dotDirectRadiusPx
    val dotColor = if (route.isStreetRouted) RouteBreadcrumb else WitcherGold.copy(alpha = 0.7f)

    var carry = dotSpacing // Start first dot slightly ahead of the player arrow
    var a = first
    for (i in 1 until pts.size) {
        val b = projectPoint(pts[i].lat, pts[i].lon)
        val segLen = hypot(b.x - a.x, b.y - a.y)
        if (segLen >= 0.5f) {
            var distAlong = carry
            while (distAlong <= segLen) {
                val t = distAlong / segLen
                val px = a.x + (b.x - a.x) * t
                val py = a.y + (b.y - a.y) * t
                if (px >= -10f && px <= size.width + 10f && py >= -10f && py <= size.height + 10f) {
                    drawCircle(
                        color = Color.Black,
                        radius = dotRadius + hud.dotOutlineExtraPx,
                        center = Offset(px, py),
                    )
                    drawCircle(color = dotColor, radius = dotRadius, center = Offset(px, py))
                }
                distAlong += dotSpacing
            }
            carry = distAlong - segLen
        }
        a = b
    }
}

private fun DrawScope.drawNextStepPointer(center: Offset, hud: HudDrawResources) {
    val tipY = center.y - hud.nextStepOrbitPx
    val pointer = hud.nextStepPath
    pointer.reset()
    pointer.moveTo(center.x, tipY - hud.nextStepTipPx)
    pointer.lineTo(center.x + hud.nextStepHalfWidthPx, tipY + hud.nextStepBasePx)
    pointer.lineTo(center.x, tipY + hud.nextStepNotchPx)
    pointer.lineTo(center.x - hud.nextStepHalfWidthPx, tipY + hud.nextStepBasePx)
    pointer.close()
    drawPath(pointer, color = Color.Black, style = Stroke(width = hud.nextStepStrokePx))
    drawPath(pointer, color = GuidanceCyan)
}

private class BrushCache {
    var radiusPx: Int = -1
    var brush: Brush? = null
}

@Composable
private fun FogMaskedMapLayer(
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
        drawRect(color = FallbackLand, blendMode = BlendMode.SrcIn)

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

private fun computeVisibleTileKeys(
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
            color = FallbackGrid,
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
            color = FallbackGrid,
            start = Offset(center.x - halfDiag, y),
            end = Offset(center.x + halfDiag, y),
            strokeWidth = strokeWidth,
            blendMode = BlendMode.SrcAtop,
        )
        y += spacing
    }
}

private fun DrawScope.drawUndiscoveredQuestionMark(
    pos: Offset,
    paint: Paint,
    hud: HudDrawResources,
) {
    drawCircle(color = Color(0xCC000000), radius = hud.undiscoveredRadiusPx, center = pos)
    drawCircle(
        color = WitcherGold.copy(alpha = 0.65f),
        radius = hud.undiscoveredRadiusPx,
        center = pos,
        style = Stroke(width = hud.undiscoveredStrokePx),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + hud.undiscoveredBaselineShiftPx, paint)
    }
}

private fun DrawScope.drawInterestedQuestionMark(
    pos: Offset,
    paint: Paint,
    hud: HudDrawResources,
) {
    drawCircle(color = GuidanceCyan.copy(alpha = 0.28f), radius = hud.interestedGlowRadiusPx, center = pos)
    drawCircle(color = Color(0xE60A0D10), radius = hud.interestedRadiusPx, center = pos)
    drawCircle(
        color = GuidanceCyan,
        radius = hud.interestedRadiusPx,
        center = pos,
        style = Stroke(width = hud.interestedStrokePx),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + hud.interestedBaselineShiftPx, paint)
    }
}

private fun DrawScope.drawDiscoveredCategoryBadge(
    pos: Offset,
    category: String,
    label: String?,
    glyphPaint: Paint,
    labelPaint: Paint,
    hud: HudDrawResources,
) {
    val r = hud.discoveredBadgeRadiusPx
    drawCircle(color = Color(0xD90A0D10), radius = r, center = pos)
    drawCircle(
        color = DiscoveredTeal,
        radius = r,
        center = pos,
        style = Stroke(width = hud.discoveredStrokePx),
    )
    val glyph = ExplorationStatsCalculator.categoryGlyph(category)
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText(glyph, pos.x, pos.y + hud.discoveredGlyphBaselineShiftPx, glyphPaint)
        if (!label.isNullOrBlank()) {
            val shortLabel = if (label.length > 16) label.take(15) + "…" else label
            canvas.nativeCanvas.drawText(
                shortLabel,
                pos.x,
                pos.y + hud.discoveredLabelOffsetPx,
                labelPaint,
            )
        }
    }
}

private fun DrawScope.drawRimChevron(
    center: Offset,
    rimRadius: Float,
    angleRad: Float,
    highlighted: Boolean,
    hud: HudDrawResources,
) {
    val tip = Offset(
        center.x + cos(angleRad) * (rimRadius + hud.rimChevronTipOutPx),
        center.y + sin(angleRad) * (rimRadius + hud.rimChevronTipOutPx),
    )
    val left = Offset(
        center.x + cos(angleRad - 0.065f) * (rimRadius - hud.rimChevronBaseInPx),
        center.y + sin(angleRad - 0.065f) * (rimRadius - hud.rimChevronBaseInPx),
    )
    val right = Offset(
        center.x + cos(angleRad + 0.065f) * (rimRadius - hud.rimChevronBaseInPx),
        center.y + sin(angleRad + 0.065f) * (rimRadius - hud.rimChevronBaseInPx),
    )
    val chevron = hud.chevronPath
    chevron.reset()
    chevron.moveTo(tip.x, tip.y)
    chevron.lineTo(left.x, left.y)
    chevron.lineTo(right.x, right.y)
    chevron.close()
    drawPath(chevron, color = if (highlighted) GuidanceCyan else WitcherGold)
}

private fun DrawScope.drawPlayerArrow(center: Offset, hud: HudDrawResources) {
    val cone = hud.conePath
    cone.reset()
    cone.moveTo(center.x, center.y)
    cone.lineTo(center.x - hud.coneHalfWidthPx, center.y - hud.coneLengthPx)
    cone.lineTo(center.x + hud.coneHalfWidthPx, center.y - hud.coneLengthPx)
    cone.close()
    drawPath(cone, color = PlayerCone)

    val arrow = hud.arrowPath
    arrow.reset()
    arrow.moveTo(center.x, center.y - hud.arrowTipPx)
    arrow.lineTo(center.x + hud.arrowHalfWidthPx, center.y + hud.arrowBasePx)
    arrow.lineTo(center.x, center.y + hud.arrowNotchPx)
    arrow.lineTo(center.x - hud.arrowHalfWidthPx, center.y + hud.arrowBasePx)
    arrow.close()
    drawPath(arrow, color = Color.Black, style = Stroke(width = hud.arrowStrokePx))
    drawPath(arrow, color = WitcherGold)
}

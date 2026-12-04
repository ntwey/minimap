package com.ntwey.minimap.ui

import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.ntwey.minimap.data.routing.WalkRoute
import com.ntwey.minimap.data.tiles.MercatorMath
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal object MinimapColors {
    val WitcherGold = Color(0xFFE8B949)
    val RouteBreadcrumb = Color(0xFFFFF4D2)
    val RouteGlow = Color(0x55E8B949)
    val GuidanceCyan = Color(0xFF38BDF8)
    val DiscoveredTeal = Color(0xFF5EEAD4)
    val RingStroke = Color(0xFF1F2937)
    val FallbackLand = Color(0xFF0E141B)
    val FallbackGrid = Color(0xFF223040)
    val PlayerCone = Color(0x33E8B949)
}

/**
 * Density-converted HUD dimensions & reusable scratch [Path] objects so the 60 Hz Canvas pass
 * respects 41mm/45mm watch densities & font scaling (P5, P6) with zero per-frame allocations (P7).
 */
internal class HudDrawResources(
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

internal fun DrawScope.drawWalkingBreadcrumbs(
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
        color = if (route.isStreetRouted) MinimapColors.RouteGlow else Color(0x3394A3B8),
        style = Stroke(
            width = if (route.isStreetRouted) hud.routeStreetWidthPx else hud.routeDirectWidthPx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )

    // Evenly-spaced Witcher-style breadcrumb dots streamed without intermediate List allocation (P7)
    val dotSpacing = if (route.isStreetRouted) hud.dotStreetSpacingPx else hud.dotDirectSpacingPx
    val dotRadius = if (route.isStreetRouted) hud.dotStreetRadiusPx else hud.dotDirectRadiusPx
    val dotColor = if (route.isStreetRouted) {
        MinimapColors.RouteBreadcrumb
    } else {
        MinimapColors.WitcherGold.copy(alpha = 0.7f)
    }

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

internal fun DrawScope.drawNextStepPointer(center: Offset, hud: HudDrawResources) {
    val tipY = center.y - hud.nextStepOrbitPx
    val pointer = hud.nextStepPath
    pointer.reset()
    pointer.moveTo(center.x, tipY - hud.nextStepTipPx)
    pointer.lineTo(center.x + hud.nextStepHalfWidthPx, tipY + hud.nextStepBasePx)
    pointer.lineTo(center.x, tipY + hud.nextStepNotchPx)
    pointer.lineTo(center.x - hud.nextStepHalfWidthPx, tipY + hud.nextStepBasePx)
    pointer.close()
    drawPath(pointer, color = Color.Black, style = Stroke(width = hud.nextStepStrokePx))
    drawPath(pointer, color = MinimapColors.GuidanceCyan)
}

internal fun DrawScope.drawUndiscoveredQuestionMark(
    pos: Offset,
    paint: Paint,
    hud: HudDrawResources,
) {
    drawCircle(color = Color(0xCC000000), radius = hud.undiscoveredRadiusPx, center = pos)
    drawCircle(
        color = MinimapColors.WitcherGold.copy(alpha = 0.65f),
        radius = hud.undiscoveredRadiusPx,
        center = pos,
        style = Stroke(width = hud.undiscoveredStrokePx),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + hud.undiscoveredBaselineShiftPx, paint)
    }
}

internal fun DrawScope.drawInterestedQuestionMark(
    pos: Offset,
    paint: Paint,
    hud: HudDrawResources,
) {
    drawCircle(
        color = MinimapColors.GuidanceCyan.copy(alpha = 0.28f),
        radius = hud.interestedGlowRadiusPx,
        center = pos,
    )
    drawCircle(color = Color(0xE60A0D10), radius = hud.interestedRadiusPx, center = pos)
    drawCircle(
        color = MinimapColors.GuidanceCyan,
        radius = hud.interestedRadiusPx,
        center = pos,
        style = Stroke(width = hud.interestedStrokePx),
    )
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText("?", pos.x, pos.y + hud.interestedBaselineShiftPx, paint)
    }
}

internal fun DrawScope.drawDiscoveredCategoryBadge(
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
        color = MinimapColors.DiscoveredTeal,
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

internal fun DrawScope.drawRimChevron(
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
    drawPath(chevron, color = if (highlighted) MinimapColors.GuidanceCyan else MinimapColors.WitcherGold)
}

internal fun DrawScope.drawPlayerArrow(center: Offset, hud: HudDrawResources) {
    val cone = hud.conePath
    cone.reset()
    cone.moveTo(center.x, center.y)
    cone.lineTo(center.x - hud.coneHalfWidthPx, center.y - hud.coneLengthPx)
    cone.lineTo(center.x + hud.coneHalfWidthPx, center.y - hud.coneLengthPx)
    cone.close()
    drawPath(cone, color = MinimapColors.PlayerCone)

    val arrow = hud.arrowPath
    arrow.reset()
    arrow.moveTo(center.x, center.y - hud.arrowTipPx)
    arrow.lineTo(center.x + hud.arrowHalfWidthPx, center.y + hud.arrowBasePx)
    arrow.lineTo(center.x, center.y + hud.arrowNotchPx)
    arrow.lineTo(center.x - hud.arrowHalfWidthPx, center.y + hud.arrowBasePx)
    arrow.close()
    drawPath(arrow, color = Color.Black, style = Stroke(width = hud.arrowStrokePx))
    drawPath(arrow, color = MinimapColors.WitcherGold)
}

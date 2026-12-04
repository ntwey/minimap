package com.ntwey.minimap.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import com.ntwey.minimap.R
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

private val CodexCardBg = Color(0xFF141920)
private val CodexBarTrack = Color(0xFF253040)
private val CodexGold = Color(0xFFE8B949)
private val CodexTeal = Color(0xFF5EEAD4)
private val CodexSlate = Color(0xFF94A3B8)

/**
 * Wear OS Witcher-style Landmark Codex & Exploration Stats screen (F1 + F7).
 * - Displays city fog-cleared %, unique explored km, landmark completion bar, and category progress.
 * - Lists every discovered landmark sorted by most recent discovery, with rotary crown scrolling.
 * - Tapping a landmark opens its full journal entry with a "Guide me back" walking-route action.
 */
@Composable
fun LandmarkCodexScreen(
    state: MinimapUiState,
    onGuideToPoi: (String) -> Unit,
    onClose: () -> Unit,
) {
    var selectedPoiId by remember { mutableStateOf<String?>(null) }
    val selectedPoi = selectedPoiId?.let { id -> state.pois.firstOrNull { it.id == id } }

    BackHandler {
        if (selectedPoi != null) {
            selectedPoiId = null
        } else {
            onClose()
        }
    }

    if (selectedPoi != null) {
        LandmarkDetailView(
            poi = selectedPoi,
            userLat = state.lat,
            userLon = state.lon,
            onGuideBack = {
                onGuideToPoi(selectedPoi.id)
                onClose()
            },
            onBack = { selectedPoiId = null },
        )
        return
    }

    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val discoveredPois = remember(state.pois) {
        state.pois
            .filter { it.discovered }
            .sortedWith(
                compareByDescending<PoiEntity> { it.discoveredAt ?: 0L }
                    .thenBy { it.name.lowercase() }
            )
    }
    val stats = state.explorationStats

    Scaffold(
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        ScalingLazyColumn(
            state = listState,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                    focusRequester = focusRequester,
                )
                .focusRequester(focusRequester),
        ) {
            item(key = "codex_title") {
                Text(
                    text = stringResource(R.string.codex_title),
                    color = CodexGold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }

            item(key = "stats_card") {
                ExplorationStatsCard(
                    cityName = state.cityName,
                    stats = stats,
                )
            }

            if (discoveredPois.isEmpty()) {
                item(key = "codex_empty") {
                    Text(
                        text = stringResource(R.string.codex_empty_hint),
                        color = CodexSlate,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            } else {
                item(key = "discovered_header") {
                    Text(
                        text = stringResource(R.string.codex_section_discovered, discoveredPois.size),
                        color = CodexTeal,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                items(discoveredPois, key = { it.id }) { poi ->
                    val distMeters = MercatorMath.haversineMeters(
                        state.lat, state.lon, poi.lat, poi.lon
                    ).roundToInt()
                    val distLabel = if (distMeters >= 1000) {
                        stringResource(R.string.distance_km, distMeters / 1000.0)
                    } else {
                        stringResource(R.string.distance_m, distMeters)
                    }
                    val dateLabel = poi.discoveredAt?.let { formatShortDiscoveryDate(it) }
                    val subtitle = if (dateLabel != null) {
                        stringResource(R.string.codex_item_meta, dateLabel, distLabel)
                    } else {
                        distLabel
                    }

                    Chip(
                        onClick = { selectedPoiId = poi.id },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = CodexCardBg,
                            contentColor = Color.White,
                            secondaryContentColor = CodexSlate,
                        ),
                        icon = {
                            Text(
                                text = ExplorationStatsCalculator.categoryGlyph(poi.category),
                                color = CodexGold,
                                fontSize = 15.sp,
                            )
                        },
                        label = {
                            Text(
                                text = poi.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        },
                        secondaryLabel = {
                            Text(
                                text = subtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 10.sp,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (stats.categoryBreakdown.isNotEmpty()) {
                item(key = "categories_header") {
                    Text(
                        text = stringResource(R.string.codex_section_categories),
                        color = CodexGold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                items(stats.categoryBreakdown, key = { "cat_${it.category}" }) { cat ->
                    CategoryProgressRow(progress = cat)
                }
            }

            item(key = "back_to_map") {
                Chip(
                    onClick = onClose,
                    colors = ChipDefaults.chipColors(
                        backgroundColor = CodexGold,
                        contentColor = Color.Black,
                    ),
                    label = {
                        Text(
                            text = stringResource(R.string.codex_back_to_map),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ExplorationStatsCard(
    cityName: String,
    stats: ExplorationStats,
) {
    val barColor = if (stats.landmarkCompletionFraction >= 0.999f) CodexTeal else CodexGold

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CodexCardBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = cityName,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        Text(
            text = stringResource(
                R.string.codex_stats_landmarks,
                stats.discoveredCount,
                stats.totalPoiCount,
            ),
            color = CodexGold,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )

        // Completion progress bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(CodexBarTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(stats.landmarkCompletionFraction.coerceIn(0f, 1f))
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(barColor),
            )
        }

        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
        ) {
            Text(
                text = stringResource(R.string.codex_stats_fog_pct, stats.fogClearedPercent),
                color = CodexTeal,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.codex_stats_explored_km, stats.uniqueExploredKm),
                color = CodexSlate,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun CategoryProgressRow(progress: CategoryProgress) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CodexCardBg)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = "${ExplorationStatsCalculator.categoryGlyph(progress.category)} ${
                ExplorationStatsCalculator.formatCategoryLabel(progress.category)
            }",
            color = Color.White,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.ambient_progress_count, progress.discovered, progress.total),
            color = if (progress.discovered == progress.total && progress.total > 0) CodexTeal else CodexGold,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun LandmarkDetailView(
    poi: PoiEntity,
    userLat: Double,
    userLon: Double,
    onGuideBack: () -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(poi.id) {
        focusRequester.requestFocus()
    }

    val distMeters = MercatorMath.haversineMeters(userLat, userLon, poi.lat, poi.lon).roundToInt()
    val distLabel = if (distMeters >= 1000) {
        stringResource(R.string.distance_km, distMeters / 1000.0)
    } else {
        stringResource(R.string.distance_m, distMeters)
    }

    Scaffold(
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        ScalingLazyColumn(
            state = listState,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollableState = listState),
                    focusRequester = focusRequester,
                )
                .focusRequester(focusRequester),
        ) {
            item(key = "detail_glyph") {
                Text(
                    text = ExplorationStatsCalculator.categoryGlyph(poi.category),
                    color = CodexGold,
                    fontSize = 22.sp,
                )
            }

            item(key = "detail_name") {
                Text(
                    text = poi.name,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }

            item(key = "detail_meta") {
                val categoryText = ExplorationStatsCalculator.formatCategoryLabel(poi.category)
                Text(
                    text = stringResource(R.string.codex_detail_meta, categoryText, distLabel),
                    color = CodexTeal,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
            }

            poi.discoveredAt?.let { ts ->
                item(key = "detail_date") {
                    Text(
                        text = stringResource(R.string.codex_discovered_on, formatShortDiscoveryDate(ts)),
                        color = CodexSlate,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (poi.hint.isNotBlank()) {
                item(key = "detail_hint") {
                    Text(
                        text = poi.hint,
                        color = Color(0xFFCBD5E1),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            item(key = "detail_guide") {
                Spacer(modifier = Modifier.height(2.dp))
                Chip(
                    onClick = onGuideBack,
                    colors = ChipDefaults.chipColors(
                        backgroundColor = CodexGold,
                        contentColor = Color.Black,
                    ),
                    label = {
                        Text(
                            text = stringResource(R.string.codex_guide_me_back),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            item(key = "detail_back") {
                Chip(
                    onClick = onBack,
                    colors = ChipDefaults.chipColors(
                        backgroundColor = CodexCardBg,
                        contentColor = Color.White,
                    ),
                    label = {
                        Text(
                            text = stringResource(R.string.codex_back),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun formatShortDiscoveryDate(timestampMs: Long): String {
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        .format(Date(timestampMs))
}

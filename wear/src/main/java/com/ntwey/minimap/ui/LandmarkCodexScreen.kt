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
import com.ntwey.minimap.data.DistanceFormatter
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MercatorMath
import java.text.DateFormat
import java.util.Date

private val CodexCardBg = Color(0xFF141920)
private val CodexBarTrack = Color(0xFF253040)
private val CodexGold = Color(0xFFE8B949)
private val CodexTeal = Color(0xFF5EEAD4)
private val CodexSlate = Color(0xFF94A3B8)

/**
 * Wear OS Witcher-style Landmark Codex, Quests & Exploration Stats screen (F1, F7, F11).
 * - Displays city fog-cleared %, unique explored km, landmark completion bar, and category progress.
 * - Shows the Daily Mystery '?' target, active exploration quests/milestones, and discovered landmarks.
 * - Tapping a landmark opens its full journal entry with a "Guide me back" walking-route action.
 */
@Composable
fun LandmarkCodexScreen(
    state: MinimapUiState,
    onGuideToPoi: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
    onClose: () -> Unit,
) {
    var selectedPoiId by remember { mutableStateOf<String?>(null) }
    val selectedPoi = selectedPoiId?.let { id -> state.pois.firstOrNull { it.id == id } }
    val useImperial = state.settings.useImperialUnits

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
            useImperialUnits = useImperial,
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
                    useImperialUnits = useImperial,
                )
            }

            if (state.workoutMetrics.isActive) {
                item(key = "workout_card") {
                    WalkWorkoutCard(
                        metrics = state.workoutMetrics,
                        useImperialUnits = useImperial,
                    )
                }
            }

            state.dailyMystery?.let { daily ->
                item(key = "daily_mystery") {
                    DailyMysteryCard(
                        daily = daily,
                        onPinDaily = {
                            onGuideToPoi(daily.poiId)
                            onClose()
                        },
                    )
                }
            }

            if (state.quests.isNotEmpty()) {
                item(key = "quests_header") {
                    Text(
                        text = stringResource(R.string.codex_section_quests),
                        color = CodexGold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                items(state.quests, key = { it.id }) { quest ->
                    QuestProgressRow(quest = quest)
                }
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
                    )
                    val distLabel = DistanceFormatter.formatMeters(distMeters, useImperial)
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

            item(key = "open_settings") {
                Chip(
                    onClick = onOpenSettings,
                    colors = ChipDefaults.chipColors(
                        backgroundColor = CodexCardBg,
                        contentColor = Color.White,
                    ),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_open_button),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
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
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DailyMysteryCard(
    daily: DailyMysteryQuest,
    onPinDaily: () -> Unit,
) {
    val categoryLabel = ExplorationStatsCalculator.formatCategoryLabel(daily.category)
    val glyph = ExplorationStatsCalculator.categoryGlyph(daily.category)
    Chip(
        onClick = onPinDaily,
        colors = ChipDefaults.chipColors(
            backgroundColor = if (daily.completed) Color(0xFF102A26) else Color(0xFF261E0D),
            contentColor = if (daily.completed) CodexTeal else CodexGold,
            secondaryContentColor = Color.White,
        ),
        icon = {
            Text(
                text = if (daily.completed) "✓" else glyph,
                color = if (daily.completed) CodexTeal else CodexGold,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
        },
        label = {
            Text(
                text = stringResource(R.string.codex_daily_title),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        },
        secondaryLabel = {
            Text(
                text = if (daily.completed) {
                    stringResource(R.string.codex_daily_completed)
                } else {
                    "${stringResource(R.string.codex_daily_pin)} · $categoryLabel"
                },
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun QuestProgressRow(quest: ExplorationQuest) {
    val accent = if (quest.completed) CodexTeal else CodexGold
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CodexCardBg)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "${if (quest.completed) "✓" else quest.glyph} ${quest.title}",
                color = if (quest.completed) CodexTeal else Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${quest.current}/${quest.target}",
                color = accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(CodexBarTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(quest.progressFraction)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent),
            )
        }
    }
}

@Composable
private fun ExplorationStatsCard(
    cityName: String,
    stats: ExplorationStats,
    useImperialUnits: Boolean,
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
            text = androidx.compose.ui.res.pluralStringResource(
                R.plurals.codex_stats_landmarks,
                stats.totalPoiCount,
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
                text = DistanceFormatter.formatExploredKm(stats.uniqueExploredKm, useImperialUnits),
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
    useImperialUnits: Boolean,
    onGuideBack: () -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(poi.id) {
        focusRequester.requestFocus()
    }

    val distMeters = MercatorMath.haversineMeters(userLat, userLon, poi.lat, poi.lon)
    val distLabel = DistanceFormatter.formatMeters(distMeters, useImperialUnits)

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

@Composable
private fun WalkWorkoutCard(
    metrics: com.ntwey.minimap.health.WalkWorkoutMetrics,
    useImperialUnits: Boolean,
) {
    val summary = remember(metrics, useImperialUnits) {
        com.ntwey.minimap.health.WorkoutMetricsFormatter.formatSummaryLine(metrics, useImperialUnits)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CodexCardBg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.codex_workout_title),
            color = CodexTeal,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = summary,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatShortDiscoveryDate(timestampMs: Long): String {
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        .format(Date(timestampMs))
}

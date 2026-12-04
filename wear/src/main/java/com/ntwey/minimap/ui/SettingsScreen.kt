package com.ntwey.minimap.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.ntwey.minimap.data.AppSettings

private val SettingsCardBg = Color(0xFF141920)
private val SettingsGold = Color(0xFFE8B949)
private val SettingsTeal = Color(0xFF5EEAD4)
private val SettingsDanger = Color(0xFFEF4444)
private val SettingsSlate = Color(0xFF94A3B8)

/**
 * Wear OS Settings & City Switcher screen (F8).
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    availableCities: List<String>,
    onUpdateSettings: (AppSettings) -> Unit,
    onSelectCity: (String?) -> Unit,
    onResetProgress: () -> Unit,
    onClose: () -> Unit,
) {
    var confirmReset by remember { mutableStateOf(false) }

    BackHandler(onBack = onClose)

    val listState = rememberScalingLazyListState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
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
            item(key = "settings_title") {
                Text(
                    text = stringResource(R.string.settings_title),
                    color = SettingsGold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }

            item(key = "prefs_header") {
                Text(
                    text = stringResource(R.string.settings_section_prefs),
                    color = SettingsTeal,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            item(key = "toggle_haptics") {
                SettingToggleChip(
                    title = stringResource(R.string.settings_haptics),
                    value = stringResource(if (settings.hapticsEnabled) R.string.settings_on else R.string.settings_off),
                    highlighted = settings.hapticsEnabled,
                    onClick = { onUpdateSettings(settings.copy(hapticsEnabled = !settings.hapticsEnabled)) },
                )
            }

            item(key = "toggle_sonar") {
                SettingToggleChip(
                    title = stringResource(R.string.settings_sonar),
                    value = stringResource(if (settings.sonarEnabled) R.string.settings_on else R.string.settings_off),
                    highlighted = settings.sonarEnabled,
                    onClick = { onUpdateSettings(settings.copy(sonarEnabled = !settings.sonarEnabled)) },
                )
            }

            item(key = "toggle_units") {
                SettingToggleChip(
                    title = stringResource(R.string.settings_units),
                    value = stringResource(
                        if (settings.useImperialUnits) R.string.settings_units_imperial
                        else R.string.settings_units_metric
                    ),
                    highlighted = settings.useImperialUnits,
                    onClick = { onUpdateSettings(settings.copy(useImperialUnits = !settings.useImperialUnits)) },
                )
            }

            item(key = "toggle_workout_sync") {
                SettingToggleChip(
                    title = stringResource(R.string.settings_workout_sync),
                    value = stringResource(if (settings.workoutSyncEnabled) R.string.settings_on else R.string.settings_off),
                    highlighted = settings.workoutSyncEnabled,
                    onClick = { onUpdateSettings(settings.copy(workoutSyncEnabled = !settings.workoutSyncEnabled)) },
                )
            }

            if (availableCities.isNotEmpty()) {
                item(key = "city_header") {
                    Text(
                        text = stringResource(R.string.settings_section_city),
                        color = SettingsGold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                item(key = "city_auto") {
                    val isAuto = settings.selectedCitySlug == null
                    Chip(
                        onClick = { onSelectCity(null) },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = if (isAuto) SettingsGold else SettingsCardBg,
                            contentColor = if (isAuto) Color.Black else Color.White,
                        ),
                        label = {
                            Text(
                                text = stringResource(R.string.settings_city_auto),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                items(availableCities, key = { "city_$it" }) { slug ->
                    val isSelected = settings.selectedCitySlug == slug
                    Chip(
                        onClick = { onSelectCity(slug) },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = if (isSelected) SettingsGold else SettingsCardBg,
                            contentColor = if (isSelected) Color.Black else Color.White,
                        ),
                        label = {
                            Text(
                                text = slug.replaceFirstChar { it.uppercase() },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item(key = "reset_progress") {
                Chip(
                    onClick = {
                        if (confirmReset) {
                            confirmReset = false
                            onResetProgress()
                            onClose()
                        } else {
                            confirmReset = true
                        }
                    },
                    colors = ChipDefaults.chipColors(
                        backgroundColor = if (confirmReset) SettingsDanger else SettingsCardBg,
                        contentColor = if (confirmReset) Color.White else SettingsDanger,
                    ),
                    label = {
                        Text(
                            text = stringResource(
                                if (confirmReset) R.string.settings_reset_confirm
                                else R.string.settings_reset_progress
                            ),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                )
            }

            item(key = "settings_back") {
                Chip(
                    onClick = onClose,
                    colors = ChipDefaults.chipColors(
                        backgroundColor = SettingsCardBg,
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
private fun SettingToggleChip(
    title: String,
    value: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Chip(
        onClick = onClick,
        colors = ChipDefaults.chipColors(
            backgroundColor = SettingsCardBg,
            contentColor = Color.White,
            secondaryContentColor = if (highlighted) SettingsTeal else SettingsSlate,
        ),
        label = {
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = {
            Text(
                text = value,
                fontSize = 10.sp,
                maxLines = 1,
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

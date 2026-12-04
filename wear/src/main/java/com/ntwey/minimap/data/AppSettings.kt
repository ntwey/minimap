package com.ntwey.minimap.data

import android.content.Context
import java.util.Locale
import kotlin.math.roundToInt

data class AppSettings(
    val hapticsEnabled: Boolean = true,
    val sonarEnabled: Boolean = true,
    val useImperialUnits: Boolean = false,
    val workoutSyncEnabled: Boolean = false,
    val selectedCitySlug: String? = null,
)

/**
 * Persists user-facing preferences for the Wear OS Settings screen (F8, F10).
 */
interface SettingsStore {
    fun load(): AppSettings
    fun save(settings: AppSettings)
}

class SharedPrefsSettingsStore(context: Context) : SettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): AppSettings = AppSettings(
        hapticsEnabled = prefs.getBoolean(KEY_HAPTICS, true),
        sonarEnabled = prefs.getBoolean(KEY_SONAR, true),
        useImperialUnits = prefs.getBoolean(KEY_IMPERIAL, false),
        workoutSyncEnabled = prefs.getBoolean(KEY_WORKOUT_SYNC, false),
        selectedCitySlug = prefs.getString(KEY_CITY_SLUG, null)?.takeIf { it.isNotBlank() },
    )

    override fun save(settings: AppSettings) {
        prefs.edit()
            .putBoolean(KEY_HAPTICS, settings.hapticsEnabled)
            .putBoolean(KEY_SONAR, settings.sonarEnabled)
            .putBoolean(KEY_IMPERIAL, settings.useImperialUnits)
            .putBoolean(KEY_WORKOUT_SYNC, settings.workoutSyncEnabled)
            .putString(KEY_CITY_SLUG, settings.selectedCitySlug.orEmpty())
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "minimap_app_settings"
        private const val KEY_HAPTICS = "haptics_enabled"
        private const val KEY_SONAR = "sonar_enabled"
        private const val KEY_IMPERIAL = "use_imperial_units"
        private const val KEY_WORKOUT_SYNC = "workout_sync_enabled"
        private const val KEY_CITY_SLUG = "selected_city_slug"
    }
}

object DistanceFormatter {
    private const val METERS_PER_MILE = 1609.344
    private const val FEET_PER_METER = 3.28084

    fun formatMeters(meters: Double, useImperial: Boolean): String {
        val safeMeters = meters.coerceAtLeast(0.0)
        return if (useImperial) {
            val feet = (safeMeters * FEET_PER_METER).roundToInt()
            if (feet >= 1000) {
                String.format(Locale.US, "%.1f mi", safeMeters / METERS_PER_MILE)
            } else {
                "$feet ft"
            }
        } else {
            val m = safeMeters.roundToInt()
            if (m >= 1000) {
                String.format(Locale.US, "%.1f km", m / 1000.0)
            } else {
                "$m m"
            }
        }
    }

    fun formatExploredKm(km: Double, useImperial: Boolean): String {
        val safeKm = km.coerceAtLeast(0.0)
        return if (useImperial) {
            String.format(Locale.US, "%.1f mi", safeKm * 0.621371)
        } else {
            String.format(Locale.US, "%.1f km", safeKm)
        }
    }
}

package com.ntwey.minimap.location

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Minimal key-value backing store so [TrackingPreferences] can be unit-tested without Android mocks.
 */
internal interface BooleanPreferenceStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

private class SharedPrefsBooleanStore(context: Context) : BooleanPreferenceStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    companion object {
        private const val PREFS_NAME = "minimap_tracking_prefs"
    }
}

/**
 * Persists the user's explicit location-tracking consent across Activity resumes, notification
 * "Stop" actions, and process death (fixes S2).
 *
 * Automatic battery-saving stops (e.g. 20 minutes stationary in background) intentionally do NOT
 * flip this preference to `false`, whereas tapping "Stop" on the notification or toggling GPS off
 * in-app persists `false` until the user explicitly turns GPS back on.
 */
object TrackingPreferences {
    internal const val KEY_ENABLED_BY_USER = "tracking_enabled_by_user"
    internal const val KEY_LOCATION_PERMISSION_ASKED = "location_permission_asked"

    internal fun isEnabledByUser(store: BooleanPreferenceStore): Boolean =
        store.getBoolean(KEY_ENABLED_BY_USER, true)

    internal fun setEnabledByUser(store: BooleanPreferenceStore, enabled: Boolean) {
        store.putBoolean(KEY_ENABLED_BY_USER, enabled)
    }

    internal fun hasAskedLocationPermission(store: BooleanPreferenceStore): Boolean =
        store.getBoolean(KEY_LOCATION_PERMISSION_ASKED, false)

    internal fun markLocationPermissionAsked(store: BooleanPreferenceStore) {
        store.putBoolean(KEY_LOCATION_PERMISSION_ASKED, true)
    }

    fun isEnabledByUser(context: Context): Boolean =
        isEnabledByUser(SharedPrefsBooleanStore(context))

    fun setEnabledByUser(context: Context, enabled: Boolean) {
        setEnabledByUser(SharedPrefsBooleanStore(context), enabled)
    }

    fun hasAskedLocationPermission(context: Context): Boolean =
        hasAskedLocationPermission(SharedPrefsBooleanStore(context))

    fun markLocationPermissionAsked(context: Context) {
        markLocationPermissionAsked(SharedPrefsBooleanStore(context))
    }
}

/**
 * Single-consumer FIFO queue ensuring delivered [GeoFix] batches never overtake each other across
 * worker threads before reaching [FogDiscoveryEngine] (fixes B3).
 */
internal class SequentialFixBatchQueue(
    scope: CoroutineScope,
    onFix: suspend (GeoFix) -> Unit,
) {
    private val channel = Channel<List<GeoFix>>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (batch in channel) {
                for (fix in batch) {
                    onFix(fix)
                }
            }
        }
    }

    fun enqueue(batch: List<GeoFix>) {
        if (batch.isNotEmpty()) {
            channel.trySend(batch)
        }
    }

    fun close() {
        channel.close()
    }
}

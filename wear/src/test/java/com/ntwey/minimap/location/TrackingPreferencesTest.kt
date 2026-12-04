package com.ntwey.minimap.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class TrackingPreferencesTest {

    private class InMemoryBooleanStore : BooleanPreferenceStore {
        private val data = HashMap<String, Boolean>()
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = data[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) {
            data[key] = value
        }
    }

    @Test
    fun trackingConsentDefaultsTrueAndPersistsExplicitStopAndResume() {
        val store = InMemoryBooleanStore()

        // Enabled by default on initial permission grant
        assertTrue(TrackingPreferences.isEnabledByUser(store))

        // User taps "Stop" on ongoing notification -> stays disabled across restarts
        TrackingPreferences.setEnabledByUser(store, false)
        assertFalse(TrackingPreferences.isEnabledByUser(store))

        // User explicitly toggles GPS back on -> enabled again
        TrackingPreferences.setEnabledByUser(store, true)
        assertTrue(TrackingPreferences.isEnabledByUser(store))
    }

    @Test
    fun locationPermissionAskedFlagDefaultsFalseAndPersists() {
        val store = InMemoryBooleanStore()
        assertFalse(TrackingPreferences.hasAskedLocationPermission(store))
        TrackingPreferences.markLocationPermissionAsked(store)
        assertTrue(TrackingPreferences.hasAskedLocationPermission(store))
    }

    @Test
    fun sequentialFixBatchQueuePreservesStrictFifoOrderAcrossMultiThreadedDispatchers() = runBlocking {
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val processedTimestamps = Collections.synchronizedList(mutableListOf<Long>())

        val queue = SequentialFixBatchQueue(workerScope) { fix ->
            // Simulate variable SQLite latency on early batches so out-of-order coroutines would race
            if (fix.timestampMs % 3L == 0L) {
                delay(5L)
            }
            processedTimestamps.add(fix.timestampMs)
        }

        val expected = (1L..30L).toList()
        for (batch in expected.chunked(3)) {
            queue.enqueue(
                batch.map { ts ->
                    GeoFix(lat = 46.9480, lon = 7.4474, accuracyMeters = 5f, timestampMs = ts)
                }
            )
        }

        // Wait for all 30 fixes to drain on Dispatchers.Default
        val deadline = System.currentTimeMillis() + 5_000L
        while (processedTimestamps.size < expected.size && System.currentTimeMillis() < deadline) {
            delay(10L)
        }

        queue.close()
        workerScope.cancel()

        assertEquals(expected, processedTimestamps.toList())
    }
}

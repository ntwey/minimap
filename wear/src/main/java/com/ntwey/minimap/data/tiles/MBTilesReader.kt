package com.ntwey.minimap.data.tiles

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency SQLite `.mbtiles` reader with an in-memory LRU [ImageBitmap] cache
 * and a bounded, cancellable viewport decode pipeline so the Compose draw thread never stalls or
 * schedules side effects during DrawScope (fixes B5).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MBTilesReader(val file: File) : Closeable {

    data class TileKey(val z: Int, val x: Int, val y: Int)

    private data class CachedTile(
        val bitmap: Bitmap,
        val imageBitmap: ImageBitmap,
    )

    data class Bounds(
        val west: Double,
        val south: Double,
        val east: Double,
        val north: Double,
    ) {
        fun contains(lat: Double, lon: Double): Boolean =
            lat in south..north && lon in west..east
    }

    data class Metadata(
        val name: String,
        val minZoom: Int,
        val maxZoom: Int,
        val centerLat: Double?,
        val centerLon: Double?,
        val defaultZoom: Float?,
        val bounds: Bounds?,
    )

    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(
        file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
    )

    val metadata: Metadata = readMetadata()

    // Cap parallel SQLite reads + WebP decodes to 2 workers so crown zooming never floods threads (B5)
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(2)
    private val ioScope = CoroutineScope(SupervisorJob() + decodeDispatcher)

    // ~16 MB bitmap cache (holds ~64 decoded 256x256 ARGB_8888 tiles smoothly)
    private val cache = object : LruCache<TileKey, CachedTile>(16 * 1024 * 1024) {
        override fun sizeOf(key: TileKey, value: CachedTile): Int = value.bitmap.byteCount
    }

    private val inFlightJobs = ConcurrentHashMap<TileKey, Job>()
    private val missingKeys = ConcurrentHashMap.newKeySet<TileKey>()
    private val notifyPending = AtomicBoolean(false)

    @Volatile
    private var activeViewport: Set<TileKey> = emptySet()

    @Volatile
    private var closed = false

    private fun readMetadata(): Metadata {
        val map = mutableMapOf<String, String>()
        try {
            db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
                while (cursor.moveToNext()) {
                    map[cursor.getString(0)] = cursor.getString(1)
                }
            }
        } catch (err: android.database.sqlite.SQLiteException) {
            Log.w(TAG, "Failed reading metadata table from ${file.name}", err)
        }

        // Cross-check actual zoom range present in the tiles table
        var actualMinZ: Int? = null
        var actualMaxZ: Int? = null
        try {
            db.rawQuery("SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1)) {
                    actualMinZ = cursor.getInt(0)
                    actualMaxZ = cursor.getInt(1)
                }
            }
        } catch (err: android.database.sqlite.SQLiteException) {
            Log.w(TAG, "Failed reading zoom bounds from ${file.name}", err)
        }

        val centerParts = map["center"]?.split(",")?.map { it.trim() }
        val centerLon = centerParts?.getOrNull(0)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in -180.0..180.0 }
        val centerLat = centerParts?.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in -90.0..90.0 }
        val defaultZoom = centerParts?.getOrNull(2)?.toFloatOrNull()
            ?.takeIf { it.isFinite() && it in 0f..24f }

        val boundsParts = map["bounds"]?.split(",")?.map { it.trim().toDoubleOrNull() }
        val bounds = if (boundsParts != null && boundsParts.size == 4 && boundsParts.all { it != null && it.isFinite() }) {
            val west = boundsParts[0]!!
            val south = boundsParts[1]!!
            val east = boundsParts[2]!!
            val north = boundsParts[3]!!
            if (west in -180.0..180.0 && east in -180.0..180.0 &&
                south in -90.0..90.0 && north in -90.0..90.0 &&
                west <= east && south <= north
            ) {
                Bounds(west = west, south = south, east = east, north = north)
            } else {
                null
            }
        } else {
            null
        }

        val resolvedMinZ = (actualMinZ ?: map["minzoom"]?.toIntOrNull() ?: 13).coerceIn(0, 22)
        val resolvedMaxZ = (actualMaxZ ?: map["maxzoom"]?.toIntOrNull() ?: 17).coerceIn(resolvedMinZ, 22)

        return Metadata(
            name = (map["name"] ?: file.nameWithoutExtension).take(128),
            minZoom = resolvedMinZ,
            maxZoom = resolvedMaxZ,
            centerLat = centerLat,
            centerLon = centerLon,
            defaultZoom = defaultZoom,
            bounds = bounds,
        )
    }

    /**
     * Pure in-memory lookup safe to call during Compose's Draw pass (never touches SQLite or decodes).
     */
    fun getCachedTile(zoom: Int, xyzX: Int, xyzY: Int): ImageBitmap? {
        if (closed) return null
        return cache.get(TileKey(zoom, xyzX, xyzY))?.imageBitmap
    }

    fun isKnownMissing(zoom: Int, xyzX: Int, xyzY: Int): Boolean =
        missingKeys.contains(TileKey(zoom, xyzX, xyzY))

    /**
     * Declares the currently visible viewport tile keys, cancelling any stale queued decodes outside
     * [tiles] and scheduling bounded async decodes for missing keys with ~32 ms coalesced redraws (B5).
     */
    fun prefetchViewport(tiles: Set<TileKey>, onBatchLoaded: () -> Unit) {
        if (closed) return
        activeViewport = tiles

        // Cancel stale decodes from previous zoom/pan viewports immediately
        for ((key, job) in inFlightJobs) {
            if (key !in tiles) {
                job.cancel()
                inFlightJobs.remove(key, job)
            }
        }

        for (key in tiles) {
            if (cache.get(key) != null || missingKeys.contains(key)) continue
            if (inFlightJobs.containsKey(key)) continue

            val job = ioScope.launch {
                try {
                    if (closed || key !in activeViewport) return@launch
                    val decoded = decodeTileFromDb(key)
                    if (closed) return@launch
                    if (decoded != null) {
                        cache.put(key, decoded)
                    } else {
                        if (missingKeys.size > MAX_MISSING_CACHE) {
                            missingKeys.clear()
                        }
                        missingKeys.add(key)
                    }
                    scheduleCoalescedNotify(onBatchLoaded)
                } finally {
                    inFlightJobs.remove(key)
                }
            }
            val existing = inFlightJobs.putIfAbsent(key, job)
            if (existing != null) {
                job.cancel()
            }
        }
    }

    private fun scheduleCoalescedNotify(onBatchLoaded: () -> Unit) {
        if (closed || !notifyPending.compareAndSet(false, true)) return
        ioScope.launch {
            delay(REDRAW_COALESCE_MS)
            notifyPending.set(false)
            if (!closed) {
                withContext(Dispatchers.Main) {
                    if (!closed) onBatchLoaded()
                }
            }
        }
    }

    private fun decodeTileFromDb(key: TileKey): CachedTile? {
        if (closed || !db.isOpen) return null
        val tmsY = MercatorMath.xyzToTms(key.z, key.y)
        val blob: ByteArray = try {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
                arrayOf(key.z.toString(), key.x.toString(), tmsY.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getBlob(0) else null
            }
        } catch (err: android.database.sqlite.SQLiteException) {
            Log.w(TAG, "Tile query failed for z=${key.z} x=${key.x} y=${key.y}", err)
            null
        } ?: return null

        if (blob.isEmpty() || blob.size > MAX_TILE_BLOB_BYTES) {
            Log.w(TAG, "Rejected tile z=${key.z} x=${key.x} y=${key.y} with invalid blob size (${blob.size} B)")
            return null
        }

        // Probe image dimensions before allocating pixel memory to block decompression bombs (S3)
        val boundsProbe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(blob, 0, blob.size, boundsProbe)
        if (boundsProbe.outWidth !in 1..MAX_TILE_DIMENSION_PX ||
            boundsProbe.outHeight !in 1..MAX_TILE_DIMENSION_PX
        ) {
            Log.w(
                TAG,
                "Rejected tile z=${key.z} x=${key.x} y=${key.y} with dimensions " +
                    "${boundsProbe.outWidth}x${boundsProbe.outHeight}",
            )
            return null
        }

        val options = BitmapFactory.Options().apply {
            // ARGB_8888 is native to Adreno/Skia for PorterDuff SrcAtop compositing
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(blob, 0, blob.size, options)
        if (bitmap == null) {
            Log.w(TAG, "BitmapFactory failed to decode tile z=${key.z} x=${key.x} y=${key.y} (${blob.size} B)")
            return null
        }
        return CachedTile(bitmap = bitmap, imageBitmap = bitmap.asImageBitmap())
    }

    override fun close() {
        closed = true
        activeViewport = emptySet()
        ioScope.cancel()
        inFlightJobs.clear()
        missingKeys.clear()
        cache.evictAll()
        if (db.isOpen) {
            db.close()
        }
    }

    companion object {
        private const val TAG = "MBTilesReader"
        private const val MAX_MISSING_CACHE = 2048
        private const val REDRAW_COALESCE_MS = 32L
        internal const val MAX_TILE_BLOB_BYTES = 512 * 1024
        internal const val MAX_TILE_DIMENSION_PX = 512
    }
}

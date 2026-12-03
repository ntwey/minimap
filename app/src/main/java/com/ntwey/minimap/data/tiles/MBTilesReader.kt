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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight, zero-dependency SQLite `.mbtiles` reader with an in-memory LRU [ImageBitmap] cache
 * and non-blocking async decoding so the Compose draw thread never stalls on SQLite/WebP I/O.
 */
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

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ~16 MB bitmap cache (holds ~64 decoded 256x256 ARGB_8888 tiles smoothly)
    private val cache = object : LruCache<TileKey, CachedTile>(16 * 1024 * 1024) {
        override fun sizeOf(key: TileKey, value: CachedTile): Int = value.bitmap.byteCount
    }

    private val inFlight = ConcurrentHashMap.newKeySet<TileKey>()
    private val missingKeys = ConcurrentHashMap.newKeySet<TileKey>()

    @Volatile
    private var closed = false

    private fun readMetadata(): Metadata {
        val map = mutableMapOf<String, String>()
        runCatching {
            db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
                while (cursor.moveToNext()) {
                    map[cursor.getString(0)] = cursor.getString(1)
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed reading metadata table from ${file.name}", err)
        }

        // Cross-check actual zoom range present in the tiles table
        var actualMinZ: Int? = null
        var actualMaxZ: Int? = null
        runCatching {
            db.rawQuery("SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1)) {
                    actualMinZ = cursor.getInt(0)
                    actualMaxZ = cursor.getInt(1)
                }
            }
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
     * Schedule an asynchronous SQLite read + WebP/PNG decode on [Dispatchers.IO].
     * Deduplicates concurrent requests for the same tile and notifies [onLoaded] on the Main thread.
     */
    fun requestTileAsync(zoom: Int, xyzX: Int, xyzY: Int, onLoaded: () -> Unit) {
        if (closed) return
        val key = TileKey(zoom, xyzX, xyzY)
        if (cache.get(key) != null || missingKeys.contains(key)) return
        if (!inFlight.add(key)) return

        ioScope.launch {
            try {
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
                withContext(Dispatchers.Main) {
                    if (!closed) onLoaded()
                }
            } finally {
                inFlight.remove(key)
            }
        }
    }

    /**
     * Synchronous tile load using standard top-down XYZ coordinates (automatically flips Y to TMS).
     * Prefer [getCachedTile] + [requestTileAsync] on the UI thread.
     */
    fun getTile(zoom: Int, xyzX: Int, xyzY: Int): Bitmap? {
        if (closed || !db.isOpen) return null
        val key = TileKey(zoom, xyzX, xyzY)
        cache.get(key)?.let { return it.bitmap }
        if (missingKeys.contains(key)) return null

        val decoded = decodeTileFromDb(key)
        if (decoded != null) {
            cache.put(key, decoded)
            return decoded.bitmap
        }
        missingKeys.add(key)
        return null
    }

    private fun decodeTileFromDb(key: TileKey): CachedTile? {
        if (closed || !db.isOpen) return null
        val tmsY = MercatorMath.xyzToTms(key.z, key.y)
        val blob: ByteArray = runCatching {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
                arrayOf(key.z.toString(), key.x.toString(), tmsY.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getBlob(0) else null
            }
        }.onFailure { err ->
            Log.w(TAG, "Tile query failed for z=${key.z} x=${key.x} y=${key.y}", err)
        }.getOrNull() ?: return null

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
        ioScope.cancel()
        inFlight.clear()
        missingKeys.clear()
        cache.evictAll()
        if (db.isOpen) {
            db.close()
        }
    }

    companion object {
        private const val TAG = "MBTilesReader"
        private const val MAX_MISSING_CACHE = 2048
        internal const val MAX_TILE_BLOB_BYTES = 512 * 1024
        internal const val MAX_TILE_DIMENSION_PX = 512
    }
}

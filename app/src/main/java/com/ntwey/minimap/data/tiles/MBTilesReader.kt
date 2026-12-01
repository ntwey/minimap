package com.ntwey.minimap.data.tiles

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import java.io.Closeable
import java.io.File

/**
 * Lightweight, zero-dependency SQLite `.mbtiles` reader with an in-memory LRU Bitmap cache.
 */
class MBTilesReader(val file: File) : Closeable {

    data class TileKey(val z: Int, val x: Int, val y: Int)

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

    // ~16 MB bitmap cache (holds ~64 decoded 256x256 ARGB_8888 tiles smoothly)
    private val cache = object : LruCache<TileKey, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: TileKey, value: Bitmap): Int = value.byteCount
    }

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
        val centerLat = centerParts?.getOrNull(1)?.toDoubleOrNull()
        val defaultZoom = centerParts?.getOrNull(2)?.toFloatOrNull()

        val boundsParts = map["bounds"]?.split(",")?.map { it.trim().toDoubleOrNull() }
        val bounds = if (boundsParts != null && boundsParts.size == 4 && boundsParts.all { it != null }) {
            Bounds(
                west = boundsParts[0]!!,
                south = boundsParts[1]!!,
                east = boundsParts[2]!!,
                north = boundsParts[3]!!,
            )
        } else {
            null
        }

        return Metadata(
            name = map["name"] ?: file.nameWithoutExtension,
            minZoom = actualMinZ ?: map["minzoom"]?.toIntOrNull() ?: 13,
            maxZoom = actualMaxZ ?: map["maxzoom"]?.toIntOrNull() ?: 17,
            centerLat = centerLat,
            centerLon = centerLon,
            defaultZoom = defaultZoom,
            bounds = bounds,
        )
    }

    /**
     * Load a tile using standard top-down XYZ coordinates (automatically flips Y to TMS).
     * Returns null if the tile is not present in this `.mbtiles` archive.
     */
    fun getTile(zoom: Int, xyzX: Int, xyzY: Int): Bitmap? {
        if (!db.isOpen) return null
        val key = TileKey(zoom, xyzX, xyzY)
        cache.get(key)?.let { return it }

        val tmsY = MercatorMath.xyzToTms(zoom, xyzY)
        val blob: ByteArray = runCatching {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
                arrayOf(zoom.toString(), xyzX.toString(), tmsY.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getBlob(0) else null
            }
        }.getOrNull() ?: return null

        val options = BitmapFactory.Options().apply {
            // ARGB_8888 is native to Adreno/Skia for PorterDuff SrcAtop compositing
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(blob, 0, blob.size, options) ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    override fun close() {
        cache.evictAll()
        if (db.isOpen) {
            db.close()
        }
    }

    companion object {
        private const val TAG = "MBTilesReader"
    }
}

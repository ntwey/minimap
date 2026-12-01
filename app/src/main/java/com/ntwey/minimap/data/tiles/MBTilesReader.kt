package com.ntwey.minimap.data.tiles

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.Closeable
import java.io.File

/**
 * Lightweight, zero-dependency SQLite `.mbtiles` reader with an in-memory LRU Bitmap cache.
 */
class MBTilesReader(val file: File) : Closeable {

    data class TileKey(val z: Int, val x: Int, val y: Int)

    data class Metadata(
        val name: String,
        val minZoom: Int,
        val maxZoom: Int,
        val centerLat: Double?,
        val centerLon: Double?,
        val defaultZoom: Float?,
    )

    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(
        file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY,
    )

    val metadata: Metadata = readMetadata()

    // ~14 MB bitmap cache (holds ~50+ decoded 256x256 RGB_565/ARGB_8888 tiles smoothly)
    private val cache = object : LruCache<TileKey, Bitmap>(14 * 1024 * 1024) {
        override fun sizeOf(key: TileKey, value: Bitmap): Int = value.byteCount
    }

    private fun readMetadata(): Metadata {
        val map = mutableMapOf<String, String>()
        db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
            while (cursor.moveToNext()) {
                map[cursor.getString(0)] = cursor.getString(1)
            }
        }

        val centerParts = map["center"]?.split(",")?.map { it.trim() }
        val centerLon = centerParts?.getOrNull(0)?.toDoubleOrNull()
        val centerLat = centerParts?.getOrNull(1)?.toDoubleOrNull()
        val defaultZoom = centerParts?.getOrNull(2)?.toFloatOrNull()

        return Metadata(
            name = map["name"] ?: file.nameWithoutExtension,
            minZoom = map["minzoom"]?.toIntOrNull() ?: 13,
            maxZoom = map["maxzoom"]?.toIntOrNull() ?: 17,
            centerLat = centerLat,
            centerLon = centerLon,
            defaultZoom = defaultZoom,
        )
    }

    /**
     * Load a tile using standard top-down XYZ coordinates (automatically flips Y to TMS).
     * Returns null if the tile is not present in this `.mbtiles` archive.
     */
    fun getTile(zoom: Int, xyzX: Int, xyzY: Int): Bitmap? {
        val key = TileKey(zoom, xyzX, xyzY)
        cache.get(key)?.let { return it }

        val tmsY = MercatorMath.xyzToTms(zoom, xyzY)
        val blob: ByteArray? = db.rawQuery(
            "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
            arrayOf(zoom.toString(), xyzX.toString(), tmsY.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getBlob(0) else null
        }

        if (blob == null) return null

        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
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
}

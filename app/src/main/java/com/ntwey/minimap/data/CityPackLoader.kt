package com.ntwey.minimap.data

import android.content.Context
import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.tiles.MBTilesReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

/**
 * Discovers pushed `.mbtiles` and `pois.json` files inside the app's private external
 * `files/maps/` directory (`/sdcard/Android/data/com.ntwey.minimap/files/maps/`).
 */
class CityPackLoader(
    private val context: Context,
    private val dao: MinimapDao,
) {
    data class LoadedCityPack(
        val mapsDir: File,
        val reader: MBTilesReader?,
        val importedPoiCount: Int,
        val initialLat: Double,
        val initialLon: Double,
        val initialZoom: Float,
    )

    fun mapsDirectory(): File {
        val dir = context.getExternalFilesDir("maps") ?: File(context.filesDir, "maps")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    suspend fun loadCityPack(): LoadedCityPack = withContext(Dispatchers.IO) {
        val dir = mapsDirectory()

        // Pick the first available .mbtiles archive (alphabetical so naming is deterministic)
        val mbtilesFile = dir.listFiles { f ->
            f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
        }?.sortedBy { it.name }?.firstOrNull()

        val reader = mbtilesFile?.let {
            runCatching { MBTilesReader(it) }.getOrNull()
        }

        // Import any *pois*.json files without overwriting existing discovery timestamps
        val poiFiles = dir.listFiles { f ->
            f.isFile && f.extension.equals("json", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        var imported = 0
        for (poiFile in poiFiles) {
            val parsed = runCatching { parsePoisJson(poiFile.readText()) }.getOrNull().orEmpty()
            if (parsed.isNotEmpty()) {
                dao.insertPoisIfMissing(parsed)
                imported += parsed.size
            }
        }

        // If no external POIs exist yet, seed a few sample landmarks around the initial center
        // so the user can test fog clearing & '?' discovery immediately via Sim Walk.
        val initialLat = reader?.metadata?.centerLat ?: DEFAULT_LAT
        val initialLon = reader?.metadata?.centerLon ?: DEFAULT_LON
        val initialZoom = reader?.metadata?.defaultZoom ?: 16f

        if (dao.getPoiCount() == 0) {
            dao.insertPoisIfMissing(sampleDemoPois(initialLat, initialLon))
        }

        LoadedCityPack(
            mapsDir = dir,
            reader = reader,
            importedPoiCount = imported,
            initialLat = initialLat,
            initialLon = initialLon,
            initialZoom = initialZoom,
        )
    }

    companion object {
        // Default fallback center (Zurich Old Town) before first GPS fix or .mbtiles load
        const val DEFAULT_LAT = 47.3729
        const val DEFAULT_LON = 8.5408

        fun parsePoisJson(rawJson: String): List<PoiEntity> {
            val array = JSONArray(rawJson)
            val result = ArrayList<PoiEntity>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                if (!obj.has("lat") || !obj.has("lon")) continue
                result.add(
                    PoiEntity(
                        id = id,
                        name = name,
                        category = obj.optString("category", "attraction"),
                        lat = obj.getDouble("lat"),
                        lon = obj.getDouble("lon"),
                        hint = obj.optString("hint", "Sightseeing landmark"),
                    )
                )
            }
            return result
        }

        private fun sampleDemoPois(centerLat: Double, centerLon: Double): List<PoiEntity> = listOf(
            PoiEntity(
                id = "demo_viewpoint",
                name = "Old Town Overlook",
                category = "viewpoint",
                lat = centerLat + 0.0007,
                lon = centerLon + 0.0005,
                hint = "Demo '?' spot — push pois.json to replace",
            ),
            PoiEntity(
                id = "demo_monument",
                name = "Historic Spire",
                category = "monument",
                lat = centerLat - 0.0006,
                lon = centerLon + 0.0010,
                hint = "Demo '?' spot — walk within 35 m to discover",
            ),
            PoiEntity(
                id = "demo_castle",
                name = "Riverside Bastion",
                category = "castle",
                lat = centerLat + 0.0002,
                lon = centerLon - 0.0011,
                hint = "Demo '?' spot — push city.mbtiles & pois.json",
            ),
        )
    }
}

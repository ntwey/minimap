package com.ntwey.minimap.data

import android.content.Context
import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.routing.WalkGraph
import com.ntwey.minimap.data.tiles.MBTilesReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

/**
 * Discovers pushed `<city>.mbtiles`, `<city>_pois.json`, and `<city>_walk_graph.json` files inside
 * the app's private external `files/maps/` directory (`/sdcard/Android/data/com.ntwey.minimap/files/maps/`).
 *
 * Groups files by city slug so multiple city packs can coexist cleanly, selects the pack whose
 * `.mbtiles` bounds contain the current GPS position (when known), removes leftover `demo_*` POIs
 * once any real POI pack is imported, and upserts POI metadata without losing discovery state.
 */
class CityPackLoader(
    private val context: Context,
    private val dao: MinimapDao,
) {
    data class LoadedCityPack(
        val mapsDir: File,
        val activeCitySlug: String?,
        val activeBounds: MBTilesReader.Bounds?,
        val reader: MBTilesReader?,
        val walkGraph: WalkGraph?,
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

    suspend fun loadCityPack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
    ): LoadedCityPack = withContext(Dispatchers.IO) {
        val dir = mapsDirectory()

        // 1. Discover all .mbtiles packs and pick the one matching current GPS bounds (or first alphabetically)
        val mbtilesFiles = dir.listFiles { f ->
            f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        val selectedReader = selectMatchingReader(mbtilesFiles, preferredLat, preferredLon)
        val selectedSlug = selectedReader?.file?.let { deriveSlug(it.nameWithoutExtension) }

        // 2. Load matching pedestrian walk graph (<slug>_walk_graph.json, falling back to first *walk_graph*.json)
        val walkGraphFiles = dir.listFiles { f ->
            f.isFile &&
                f.extension.equals("json", ignoreCase = true) &&
                f.name.contains("walk_graph", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        val walkGraphFile = if (selectedSlug != null) {
            walkGraphFiles.firstOrNull { deriveSlug(it.nameWithoutExtension) == selectedSlug }
                ?: walkGraphFiles.firstOrNull()
        } else {
            walkGraphFiles.firstOrNull()
        }

        val walkGraph = walkGraphFile?.let {
            runCatching { WalkGraph.fromJson(it.readText()) }
                .onFailure { err ->
                    android.util.Log.e("CityPackLoader", "Failed to parse ${it.name}", err)
                }
                .getOrNull()
        }

        // 3. Import POI JSON files (tagged by city slug), preserving discovery state & clearing demo_* POIs
        val poiFiles = dir.listFiles { f ->
            f.isFile &&
                f.extension.equals("json", ignoreCase = true) &&
                !f.name.contains("walk_graph", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        var imported = 0
        var firstPoiSlug: String? = null
        for (poiFile in poiFiles) {
            val fileSlug = derivePoiFileSlug(poiFile.nameWithoutExtension, selectedSlug)
            val parsed = runCatching { parsePoisJson(poiFile.readText(), citySlug = fileSlug) }
                .getOrNull()
                .orEmpty()
            if (parsed.isNotEmpty()) {
                dao.upsertPoisPreservingDiscovery(parsed)
                imported += parsed.size
                if (firstPoiSlug == null && fileSlug.isNotEmpty()) {
                    firstPoiSlug = fileSlug
                }
            }
        }

        if (imported > 0) {
            dao.deleteDemoPois()
        }

        val activeSlug = selectedSlug ?: firstPoiSlug

        // 4. If no external POIs exist yet, seed sample landmarks so the user can test immediately via SIM
        val initialLat = selectedReader?.metadata?.centerLat ?: DEFAULT_LAT
        val initialLon = selectedReader?.metadata?.centerLon ?: DEFAULT_LON
        val initialZoom = selectedReader?.metadata?.defaultZoom ?: 16f

        if (dao.getPoiCount() == 0) {
            dao.insertPoisIfMissing(sampleDemoPois(initialLat, initialLon))
        }

        LoadedCityPack(
            mapsDir = dir,
            activeCitySlug = activeSlug,
            activeBounds = selectedReader?.metadata?.bounds,
            reader = selectedReader,
            walkGraph = walkGraph,
            importedPoiCount = imported,
            initialLat = initialLat,
            initialLon = initialLon,
            initialZoom = initialZoom,
        )
    }

    private fun selectMatchingReader(
        files: List<File>,
        preferredLat: Double?,
        preferredLon: Double?,
    ): MBTilesReader? {
        if (files.isEmpty()) return null
        if (files.size == 1 || preferredLat == null || preferredLon == null) {
            for (file in files) {
                val opened = openReaderSafely(file)
                if (opened != null) return opened
            }
            return null
        }

        var fallback: MBTilesReader? = null
        for (file in files) {
            val reader = openReaderSafely(file) ?: continue
            val bounds = reader.metadata.bounds
            if (bounds != null && bounds.contains(preferredLat, preferredLon)) {
                fallback?.close()
                return reader
            }
            if (fallback == null) {
                fallback = reader
            } else {
                reader.close()
            }
        }
        return fallback
    }

    private fun openReaderSafely(file: File): MBTilesReader? {
        return runCatching { MBTilesReader(file) }
            .onFailure { err ->
                android.util.Log.e("CityPackLoader", "Failed to open ${file.name}", err)
            }
            .getOrNull()
    }

    companion object {
        // Default fallback center (Zurich Old Town) before first GPS fix or .mbtiles load
        const val DEFAULT_LAT = 47.3729
        const val DEFAULT_LON = 8.5408
        const val DEMO_CITY_SLUG = "demo"

        internal fun deriveSlug(stem: String): String {
            return stem.lowercase()
                .removeSuffix("_walk_graph")
                .removeSuffix("_pois")
                .trim('_', '-', ' ')
        }

        private fun derivePoiFileSlug(stem: String, fallbackSlug: String?): String {
            val lower = stem.lowercase()
            if (lower == "pois") return fallbackSlug.orEmpty()
            return deriveSlug(lower)
        }

        fun parsePoisJson(rawJson: String, citySlug: String = ""): List<PoiEntity> {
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
                        citySlug = citySlug,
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
                citySlug = DEMO_CITY_SLUG,
            ),
            PoiEntity(
                id = "demo_monument",
                name = "Historic Spire",
                category = "monument",
                lat = centerLat - 0.0006,
                lon = centerLon + 0.0010,
                hint = "Demo '?' spot — walk within 35 m to discover",
                citySlug = DEMO_CITY_SLUG,
            ),
            PoiEntity(
                id = "demo_castle",
                name = "Riverside Bastion",
                category = "castle",
                lat = centerLat + 0.0002,
                lon = centerLon - 0.0011,
                hint = "Demo '?' spot — push city.mbtiles & pois.json",
                citySlug = DEMO_CITY_SLUG,
            ),
        )
    }
}

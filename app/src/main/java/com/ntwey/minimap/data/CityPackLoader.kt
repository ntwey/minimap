package com.ntwey.minimap.data

import android.content.Context
import android.util.Log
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
 * Splits loading into fast stages so `.mbtiles` tiles and `?` POIs appear immediately while
 * large pedestrian walk graphs parse asynchronously in the background.
 */
class CityPackLoader(
    private val context: Context,
    private val dao: MinimapDao,
) {
    data class OpenedTilePack(
        val mapsDir: File,
        val activeCitySlug: String?,
        val activeBounds: MBTilesReader.Bounds?,
        val reader: MBTilesReader?,
        val walkGraphFile: File?,
        val poiFiles: List<File>,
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

    /**
     * Stage 1 (fast, <15 ms): open the matching `.mbtiles` archive and locate sibling POI and
     * walk-graph files so map tiles can render immediately.
     */
    suspend fun openTilePack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
    ): OpenedTilePack = withContext(Dispatchers.IO) {
        val dir = mapsDirectory()

        val mbtilesFiles = dir.listFiles { f ->
            f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        val selectedReader = selectMatchingReader(mbtilesFiles, preferredLat, preferredLon)
        val selectedSlug = selectedReader?.file?.let { deriveSlug(it.nameWithoutExtension) }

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

        val poiFiles = dir.listFiles { f ->
            f.isFile &&
                f.extension.equals("json", ignoreCase = true) &&
                !f.name.contains("walk_graph", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()

        val activeSlug = selectedSlug ?: poiFiles.firstOrNull()?.let {
            derivePoiFileSlug(it.nameWithoutExtension, null).takeIf { s -> s.isNotEmpty() }
        }

        val initialLat = selectedReader?.metadata?.centerLat ?: DEFAULT_LAT
        val initialLon = selectedReader?.metadata?.centerLon ?: DEFAULT_LON
        val initialZoom = selectedReader?.metadata?.defaultZoom ?: 16f

        Log.i(
            TAG,
            "Opened pack dir=${dir.absolutePath} mbtiles=${selectedReader?.file?.name} " +
                "zooms=${selectedReader?.metadata?.minZoom}..${selectedReader?.metadata?.maxZoom} " +
                "bounds=${selectedReader?.metadata?.bounds} pois=${poiFiles.size} " +
                "walkGraph=${walkGraphFile?.name}",
        )

        OpenedTilePack(
            mapsDir = dir,
            activeCitySlug = activeSlug,
            activeBounds = selectedReader?.metadata?.bounds,
            reader = selectedReader,
            walkGraphFile = walkGraphFile,
            poiFiles = poiFiles,
            initialLat = initialLat,
            initialLon = initialLon,
            initialZoom = initialZoom,
        )
    }

    /**
     * Stage 2 (fast, ~15 ms): import POI JSON files preserving discovery state and cleaning up
     * leftover `demo_*` POIs once any real city pack is present.
     */
    suspend fun importPois(pack: OpenedTilePack): Int = withContext(Dispatchers.IO) {
        var imported = 0
        for (poiFile in pack.poiFiles) {
            val fileSlug = derivePoiFileSlug(poiFile.nameWithoutExtension, pack.activeCitySlug)
            val parsed = runCatching { parsePoisJson(poiFile.readText(), citySlug = fileSlug) }
                .onFailure { err ->
                    Log.e(TAG, "Failed to parse ${poiFile.name}", err)
                }
                .getOrNull()
                .orEmpty()
            if (parsed.isNotEmpty()) {
                dao.upsertPoisPreservingDiscovery(parsed)
                imported += parsed.size
            }
        }

        if (imported > 0) {
            dao.deleteDemoPois()
        } else if (dao.getPoiCount() == 0) {
            dao.insertPoisIfMissing(sampleDemoPois(pack.initialLat, pack.initialLon))
        }

        Log.i(TAG, "Imported $imported POIs (total in DB=${dao.getPoiCount()})")
        imported
    }

    /**
     * Stage 3 (async background): parse the pedestrian walk graph with zero-allocation streaming
     * scanner so street routing becomes ready without ever delaying tiles or POIs.
     */
    suspend fun loadWalkGraph(walkGraphFile: File?): WalkGraph? = withContext(Dispatchers.Default) {
        val file = walkGraphFile ?: return@withContext null
        val t0 = System.currentTimeMillis()
        runCatching { WalkGraph.fromFile(file) }
            .onSuccess { graph ->
                val dt = System.currentTimeMillis() - t0
                Log.i(
                    TAG,
                    "Loaded ${file.name} (${file.length() / 1024} KB, ${graph.nodeCount} nodes) in ${dt}ms",
                )
            }
            .onFailure { err ->
                Log.e(TAG, "Failed to parse ${file.name}", err)
            }
            .getOrNull()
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
                Log.e(TAG, "Failed to open ${file.name}", err)
            }
            .getOrNull()
    }

    companion object {
        private const val TAG = "CityPackLoader"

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

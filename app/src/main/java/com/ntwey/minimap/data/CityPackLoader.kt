package com.ntwey.minimap.data

import android.content.Context
import android.util.Log
import com.ntwey.minimap.data.db.MinimapDao
import com.ntwey.minimap.data.db.PoiEntity
import com.ntwey.minimap.data.routing.WalkGraph
import com.ntwey.minimap.data.tiles.MBTilesReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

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

    fun listAvailableCitySlugs(): List<String> {
        val dir = mapsDirectory()
        return dir.listFiles { f ->
            f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
        }?.map { deriveSlug(it.nameWithoutExtension) }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.sorted()
            .orEmpty()
    }

    /**
     * Stage 1 (fast, <15 ms): open the matching `.mbtiles` archive and locate sibling POI and
     * walk-graph files so map tiles can render immediately.
     *
     * Cancellation-safe (fixes B2): if the caller's coroutine is cancelled while `withContext`
     * completes, any newly opened [MBTilesReader] is closed immediately so SQLite descriptors
     * and background scopes never leak.
     */
    suspend fun openTilePack(
        preferredLat: Double? = null,
        preferredLon: Double? = null,
        preferredCitySlug: String? = null,
    ): OpenedTilePack {
        var openedReader: MBTilesReader? = null
        return try {
            withContext(Dispatchers.IO) {
                val dir = mapsDirectory()

                val mbtilesFiles = dir.listFiles { f ->
                    f.isFile && f.extension.equals("mbtiles", ignoreCase = true)
                }?.sortedBy { it.name }.orEmpty()

                val slugMatchedFile = preferredCitySlug?.let { slug ->
                    mbtilesFiles.firstOrNull { deriveSlug(it.nameWithoutExtension) == slug }
                }
                val selectedReader = slugMatchedFile?.let { openReaderSafely(it) }
                    ?: selectMatchingReader(mbtilesFiles, preferredLat, preferredLon)
                openedReader = selectedReader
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
        } catch (cancelled: CancellationException) {
            openedReader?.close()
            throw cancelled
        }
    }

    /**
     * Stage 2 (fast, ~15 ms): import POI JSON files preserving discovery state and cleaning up
     * leftover `demo_*` POIs once any real city pack is present.
     */
    suspend fun importPois(pack: OpenedTilePack): Int = withContext(Dispatchers.IO) {
        var imported = 0
        for (poiFile in pack.poiFiles) {
            val lengthBytes = poiFile.length()
            if (lengthBytes <= 0L || lengthBytes > MAX_POI_FILE_BYTES) {
                Log.w(TAG, "Skipping POI file ${poiFile.name} with out-of-bounds size ($lengthBytes B)")
                continue
            }
            val fileSlug = derivePoiFileSlug(poiFile.nameWithoutExtension, pack.activeCitySlug)
            val parsed = try {
                parsePoisJson(poiFile.readText(), citySlug = fileSlug)
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                Log.e(TAG, "Failed to parse ${poiFile.name}", err)
                emptyList()
            }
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
        val lengthBytes = file.length()
        if (lengthBytes <= 0L || lengthBytes > WalkGraph.MAX_GRAPH_FILE_BYTES) {
            Log.w(TAG, "Skipping walk graph ${file.name} with out-of-bounds size ($lengthBytes B)")
            return@withContext null
        }
        val t0 = System.currentTimeMillis()
        try {
            val graph = WalkGraph.fromFile(file)
            val dt = System.currentTimeMillis() - t0
            Log.i(
                TAG,
                "Loaded ${file.name} (${lengthBytes / 1024} KB, ${graph.nodeCount} nodes) in ${dt}ms",
            )
            graph
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            Log.e(TAG, "Failed to parse ${file.name}", err)
            null
        }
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
        try {
            for (file in files) {
                val reader = openReaderSafely(file) ?: continue
                val bounds = reader.metadata.bounds
                if (bounds != null && bounds.contains(preferredLat, preferredLon)) {
                    fallback?.close()
                    fallback = null
                    return reader
                }
                if (fallback == null) {
                    fallback = reader
                } else {
                    reader.close()
                }
            }
            return fallback
        } catch (err: Throwable) {
            fallback?.close()
            throw err
        }
    }

    private fun openReaderSafely(file: File): MBTilesReader? {
        return try {
            MBTilesReader(file)
        } catch (err: Exception) {
            Log.e(TAG, "Failed to open ${file.name}", err)
            null
        }
    }

    companion object {
        private const val TAG = "CityPackLoader"

        /** Cap untrusted POI JSON reads to 4 MB so malformed/wrong files cannot OOM the watch (S3). */
        const val MAX_POI_FILE_BYTES = 4L * 1024L * 1024L
        private const val MAX_TEXT_FIELD_LEN = 256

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

        internal fun isValidLatLon(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

        /**
         * Parses POI entries defensively in pure Kotlin (fixes S3 and enables pure-JVM unit tests):
         * - Isolates bad individual items instead of failing the entire city's POI list.
         * - Rejects `NaN`, `Infinity`, and out-of-range WGS84 coordinates.
         * - Resolves localized landmark names from optional `"names": {"en": ..., "de": ...}` using
         *   [preferredLang] (defaults to device locale, falling back to `"name"` — F12).
         */
        fun parsePoisJson(
            rawJson: String,
            citySlug: String = "",
            preferredLang: String = Locale.getDefault().language,
        ): List<PoiEntity> {
            val reader = MiniJsonReader(rawJson)
            val records = reader.readTopLevelObjectList()
            val langKey = preferredLang.trim().lowercase(Locale.US)
            val result = ArrayList<PoiEntity>(records.size)
            for (fields in records) {
                val id = (fields["id"] as? String)
                    ?.trim()
                    ?.take(MAX_TEXT_FIELD_LEN)
                    ?.takeIf { it.isNotEmpty() } ?: continue

                @Suppress("UNCHECKED_CAST")
                val localizedNames = fields["names"] as? Map<String, Any?>
                val localizedName = if (langKey.isNotEmpty()) {
                    (localizedNames?.get(langKey) as? String)
                        ?.trim()
                        ?.take(MAX_TEXT_FIELD_LEN)
                        ?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                val name = localizedName
                    ?: (fields["name"] as? String)
                        ?.trim()
                        ?.take(MAX_TEXT_FIELD_LEN)
                        ?.takeIf { it.isNotEmpty() }
                    ?: continue

                val lat = (fields["lat"] as? Double) ?: continue
                val lon = (fields["lon"] as? Double) ?: continue
                if (!isValidLatLon(lat, lon)) continue

                val category = (fields["category"] as? String)
                    ?.trim()
                    ?.take(64)
                    ?.takeIf { it.isNotEmpty() } ?: "attraction"
                val hint = (fields["hint"] as? String)
                    ?.trim()
                    ?.take(MAX_TEXT_FIELD_LEN)
                    ?.takeIf { it.isNotEmpty() } ?: "Sightseeing landmark"

                result.add(
                    PoiEntity(
                        id = id,
                        name = name,
                        category = category,
                        lat = lat,
                        lon = lon,
                        hint = hint,
                        citySlug = citySlug,
                    )
                )
            }
            return result
        }

        private class MiniJsonReader(private val src: String) {
            private var pos = 0
            private val len = src.length

            fun readTopLevelObjectList(): List<Map<String, Any?>> {
                skipWs()
                expect('[')
                val out = ArrayList<Map<String, Any?>>()
                skipWs()
                if (peek() == ']') {
                    pos++
                    return out
                }
                while (pos < len) {
                    skipWs()
                    if (peek() == '{') {
                        out.add(readObject())
                    } else {
                        skipValue()
                    }
                    skipWs()
                    when (val c = peek()) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return out
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at pos $pos, found '$c'")
                    }
                }
                throw IllegalArgumentException("Unterminated JSON array")
            }

            private fun readObject(): Map<String, Any?> {
                expect('{')
                val map = LinkedHashMap<String, Any?>(8)
                skipWs()
                if (peek() == '}') {
                    pos++
                    return map
                }
                while (pos < len) {
                    skipWs()
                    val key = readString()
                    skipWs()
                    expect(':')
                    skipWs()
                    map[key] = if (key == "names" && peek() == '{') {
                        readObject()
                    } else {
                        readScalarOrSkipContainer()
                    }
                    skipWs()
                    when (val c = peek()) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return map
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at pos $pos, found '$c'")
                    }
                }
                throw IllegalArgumentException("Unterminated JSON object")
            }

            private fun readScalarOrSkipContainer(): Any? {
                return when (val c = peek()) {
                    '"' -> readString()
                    '{', '[' -> {
                        skipValue()
                        null
                    }
                    't' -> {
                        consumeLiteral("true")
                        true
                    }
                    'f' -> {
                        consumeLiteral("false")
                        false
                    }
                    'n' -> {
                        consumeLiteral("null")
                        null
                    }
                    else -> if (c == '-' || c in '0'..'9') readNumber()
                    else throw IllegalArgumentException("Unexpected value char '$c' at pos $pos")
                }
            }

            private fun skipValue() {
                when (peek()) {
                    '"' -> readString()
                    '{' -> readObject()
                    '[' -> {
                        expect('[')
                        skipWs()
                        if (peek() == ']') {
                            pos++
                            return
                        }
                        while (pos < len) {
                            skipWs()
                            skipValue()
                            skipWs()
                            when (peek()) {
                                ',' -> pos++
                                ']' -> {
                                    pos++
                                    return
                                }
                                else -> throw IllegalArgumentException("Malformed nested array at pos $pos")
                            }
                        }
                        throw IllegalArgumentException("Unterminated nested array")
                    }
                    else -> readScalarOrSkipContainer()
                }
            }

            private fun readString(): String {
                expect('"')
                val sb = StringBuilder()
                while (pos < len) {
                    when (val c = src[pos++]) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= len) throw IllegalArgumentException("Unterminated string escape")
                            when (val esc = src[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 > len) throw IllegalArgumentException("Invalid \\u escape")
                                    val code = src.substring(pos, pos + 4).toInt(16)
                                    pos += 4
                                    sb.append(code.toChar())
                                }
                                else -> sb.append(esc)
                            }
                        }
                        else -> sb.append(c)
                    }
                }
                throw IllegalArgumentException("Unterminated JSON string")
            }

            private fun readNumber(): Double? {
                val start = pos
                while (pos < len) {
                    val c = src[pos]
                    if (c in '0'..'9' || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                        pos++
                    } else {
                        break
                    }
                }
                return src.substring(start, pos).toDoubleOrNull()
            }

            private fun consumeLiteral(lit: String) {
                if (!src.startsWith(lit, pos)) {
                    throw IllegalArgumentException("Expected '$lit' at pos $pos")
                }
                pos += lit.length
            }

            private fun skipWs() {
                while (pos < len && src[pos].isWhitespace()) pos++
            }

            private fun peek(): Char =
                if (pos < len) src[pos] else '\u0000'

            private fun expect(expected: Char) {
                if (pos >= len || src[pos] != expected) {
                    throw IllegalArgumentException("Expected '$expected' at pos $pos")
                }
                pos++
            }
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

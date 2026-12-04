package com.ntwey.minimap.wear

import com.ntwey.minimap.data.db.VisitedCellEntity

/**
 * Shared Wear OS Data Layer protocol constants, filename/size validation, and progress backup
 * JSON codec used by [CityPackReceiverService] on the watch and the `:mobile` companion app (F9).
 */
object CityPackTransferProtocol {
    const val PATH_PREFIX = "/minimap"
    const val CITY_PACK_CHANNEL_PREFIX = "/minimap/citypack/"
    const val BACKUP_REQUEST_MESSAGE_PATH = "/minimap/backup/request"
    const val BACKUP_EXPORT_CHANNEL_PATH = "/minimap/backup/export"
    const val BACKUP_RESTORE_CHANNEL_PATH = "/minimap/backup/restore"

    const val MAX_MBTILES_BYTES = 128L * 1024L * 1024L
    const val MAX_WALK_GRAPH_BYTES = 24L * 1024L * 1024L
    const val MAX_POIS_BYTES = 4L * 1024L * 1024L
    const val MAX_BACKUP_BYTES = 16L * 1024L * 1024L

    private val SAFE_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}$")

    /**
     * Validates and sanitizes an incoming city-pack filename from the Wear Data Layer.
     * Blocks path traversal (`..`, `/`, `\`), dotfiles, and unexpected file extensions.
     */
    fun sanitizeTransferFilename(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) {
            return null
        }
        if (!SAFE_NAME_REGEX.matches(trimmed)) return null
        val lower = trimmed.lowercase()
        if (!lower.endsWith(".mbtiles") && !lower.endsWith(".json")) return null
        return trimmed
    }

    fun maxBytesForFilename(filename: String): Long {
        val lower = filename.lowercase()
        return when {
            lower.endsWith(".mbtiles") -> MAX_MBTILES_BYTES
            lower.contains("walk_graph") -> MAX_WALK_GRAPH_BYTES
            else -> MAX_POIS_BYTES
        }
    }
}

data class ProgressBackupPayload(
    val version: Int = 1,
    val visitedCells: List<VisitedCellEntity>,
    val discoveredPois: Map<String, Long>,
)

/**
 * Pure-Kotlin JSON encoder/decoder for exploration progress backups (`visited_cells` +
 * discovered POI IDs/timestamps) so watch <-> phone backup & restore is zero-dependency and testable.
 */
object ProgressBackupCodec {

    fun encode(payload: ProgressBackupPayload): ByteArray {
        val sb = StringBuilder(payload.visitedCells.size * 18 + payload.discoveredPois.size * 36 + 64)
        sb.append("{\"version\":").append(payload.version).append(",\"cells\":[")
        for (i in payload.visitedCells.indices) {
            if (i > 0) sb.append(',')
            val cell = payload.visitedCells[i]
            sb.append('[').append(cell.gx).append(',').append(cell.gy).append(']')
        }
        sb.append("],\"discovered\":{")
        var first = true
        for ((poiId, ts) in payload.discoveredPois) {
            if (!first) sb.append(',')
            first = false
            appendJsonString(sb, poiId)
            sb.append(':').append(ts)
        }
        sb.append("}}")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): ProgressBackupPayload {
        val src = bytes.toString(Charsets.UTF_8)
        val cells = parseCellsArray(src)
        val discovered = parseDiscoveredMap(src)
        return ProgressBackupPayload(
            version = 1,
            visitedCells = cells,
            discoveredPois = discovered,
        )
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    private fun parseCellsArray(src: String): List<VisitedCellEntity> {
        val keyIdx = src.indexOf("\"cells\"")
        if (keyIdx < 0) return emptyList()
        val open = src.indexOf('[', keyIdx)
        if (open < 0) return emptyList()
        val close = findMatchingBracket(src, open, '[', ']')
        if (close <= open) return emptyList()

        val out = ArrayList<VisitedCellEntity>()
        var i = open + 1
        var expectingX = true
        var pendingX = 0
        while (i < close) {
            val c = src[i]
            if (c == '-' || c in '0'..'9') {
                val start = i
                i++
                while (i < close && src[i] in '0'..'9') i++
                val num = src.substring(start, i).toIntOrNull()
                if (num != null) {
                    if (expectingX) {
                        pendingX = num
                        expectingX = false
                    } else {
                        out.add(VisitedCellEntity(pendingX, num))
                        expectingX = true
                    }
                }
            } else {
                i++
            }
        }
        return out
    }

    private fun parseDiscoveredMap(src: String): Map<String, Long> {
        val keyIdx = src.indexOf("\"discovered\"")
        if (keyIdx < 0) return emptyMap()
        val open = src.indexOf('{', keyIdx)
        if (open < 0) return emptyMap()
        val close = findMatchingBracket(src, open, '{', '}')
        if (close <= open) return emptyMap()

        val out = LinkedHashMap<String, Long>()
        var i = open + 1
        while (i < close) {
            while (i < close && src[i] != '"') i++
            if (i >= close) break
            val (poiId, afterKey) = readJsonString(src, i, close)
            i = afterKey
            val colon = src.indexOf(':', i)
            if (colon < 0 || colon >= close) break
            i = colon + 1
            while (i < close && src[i].isWhitespace()) i++
            val numStart = i
            if (i < close && src[i] == '-') i++
            while (i < close && src[i] in '0'..'9') i++
            val ts = src.substring(numStart, i).toLongOrNull()
            if (poiId.isNotBlank() && ts != null) {
                out[poiId] = ts
            }
        }
        return out
    }

    private fun readJsonString(src: String, startQuote: Int, limit: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startQuote + 1
        while (i < limit) {
            val c = src[i++]
            if (c == '"') return sb.toString() to i
            if (c == '\\' && i < limit) {
                val esc = src[i++]
                when (esc) {
                    '"', '\\', '/' -> sb.append(esc)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(esc)
                }
            } else {
                sb.append(c)
            }
        }
        return sb.toString() to i
    }

    private fun findMatchingBracket(src: String, openIdx: Int, openCh: Char, closeCh: Char): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIdx until src.length) {
            val c = src[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    openCh -> depth++
                    closeCh -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return -1
    }
}

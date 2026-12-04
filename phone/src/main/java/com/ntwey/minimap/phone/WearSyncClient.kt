package com.ntwey.minimap.phone

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

data class ConnectedWatchNode(
    val id: String,
    val displayName: String,
)

/**
 * Shared protocol & bus between [PhoneBackupReceiverService] and [CompanionViewModel].
 */
object PhoneWearProtocol {
    const val CITY_PACK_CHANNEL_PREFIX = "/minimap/citypack/"
    const val BACKUP_REQUEST_MESSAGE_PATH = "/minimap/backup/request"
    const val BACKUP_EXPORT_CHANNEL_PATH = "/minimap/backup/export"
    const val BACKUP_RESTORE_CHANNEL_PATH = "/minimap/backup/restore"
    const val MAX_BACKUP_BYTES = 16L * 1024L * 1024L

    private val SAFE_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}$")

    fun sanitizeCityPackFilename(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) {
            return null
        }
        if (!SAFE_NAME_REGEX.matches(trimmed)) return null
        val lower = trimmed.lowercase()
        if (!lower.endsWith(".mbtiles") && !lower.endsWith(".json")) return null
        return trimmed
    }

    private val _backupSaved = MutableSharedFlow<File>(extraBufferCapacity = 4)
    val backupSaved: SharedFlow<File> = _backupSaved.asSharedFlow()

    fun emitBackupSaved(file: File) {
        _backupSaved.tryEmit(file)
    }

    fun backupsDirectory(context: Context): File {
        val dir = File(context.filesDir, "backups")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
}

/**
 * Phone-side Wear OS Data Layer client (F9) using `NodeClient`, `ChannelClient`, and `MessageClient`
 * to stream `.mbtiles` / `_pois.json` / `_walk_graph.json` packs and exploration backups to the watch.
 */
class WearSyncClient(private val context: Context) {

    private val nodeClient = Wearable.getNodeClient(context)
    private val channelClient = Wearable.getChannelClient(context)
    private val messageClient = Wearable.getMessageClient(context)

    suspend fun findConnectedWatches(): List<ConnectedWatchNode> = withContext(Dispatchers.IO) {
        nodeClient.connectedNodes.await().map { node ->
            ConnectedWatchNode(id = node.id, displayName = node.displayName)
        }
    }

    fun resolveDisplayNameAndSize(uri: Uri): Pair<String?, Long> {
        var name: String? = null
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
        return name to size
    }

    suspend fun sendCityPackUri(
        nodeId: String,
        uri: Uri,
        filename: String,
        expectedBytes: Long,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val safeName = PhoneWearProtocol.sanitizeCityPackFilename(filename)
            ?: throw IllegalArgumentException("Unsupported city-pack filename: $filename")
        val path = PhoneWearProtocol.CITY_PACK_CHANNEL_PREFIX + safeName
        val channel = channelClient.openChannel(nodeId, path).await()
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open selected file: $safeName")
            input.use { src ->
                channelClient.getOutputStream(channel).await().use { dst ->
                    val buffer = ByteArray(16 * 1024)
                    var sent = 0L
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                        sent += read
                        if (expectedBytes > 0L) {
                            onProgress((sent.toFloat() / expectedBytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                    dst.flush()
                }
            }
            onProgress(1f)
        } finally {
            withContext(NonCancellable) {
                try {
                    channelClient.close(channel).await()
                } catch (_: Exception) {
                    // Best-effort channel cleanup
                }
            }
        }
    }

    suspend fun requestBackupFromWatch(nodeId: String) = withContext(Dispatchers.IO) {
        messageClient.sendMessage(
            nodeId,
            PhoneWearProtocol.BACKUP_REQUEST_MESSAGE_PATH,
            ByteArray(0),
        ).await()
    }

    suspend fun restoreBackupFileToWatch(nodeId: String, backupFile: File) = withContext(Dispatchers.IO) {
        val channel = channelClient
            .openChannel(nodeId, PhoneWearProtocol.BACKUP_RESTORE_CHANNEL_PATH)
            .await()
        try {
            backupFile.inputStream().use { src ->
                channelClient.getOutputStream(channel).await().use { dst ->
                    src.copyTo(dst, bufferSize = 16 * 1024)
                    dst.flush()
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    channelClient.close(channel).await()
                } catch (_: Exception) {
                    // Best-effort channel cleanup
                }
            }
        }
    }
}

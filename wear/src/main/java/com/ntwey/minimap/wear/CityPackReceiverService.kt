package com.ntwey.minimap.wear

import android.util.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.ntwey.minimap.data.CityPackLoader
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.location.TrackingStateBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Watch-side Wear OS Data Layer receiver (F9):
 * - Streams city-pack files (`.mbtiles`, `_pois.json`, `_walk_graph.json`) sent from the `:phone`
 *   companion app directly into `files/maps/` atomically (no `adb push` required!).
 * - Handles progress backup export (`/minimap/backup/request` -> `/minimap/backup/export`) and
 *   progress restore (`/minimap/backup/restore`).
 */
class CityPackReceiverService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val path = channel.path
        serviceScope.launch {
            try {
                when {
                    path.startsWith(CityPackTransferProtocol.CITY_PACK_CHANNEL_PREFIX) -> {
                        val rawName = path.removePrefix(CityPackTransferProtocol.CITY_PACK_CHANNEL_PREFIX)
                        receiveCityPackFile(channel, rawName)
                    }
                    path == CityPackTransferProtocol.BACKUP_RESTORE_CHANNEL_PATH -> {
                        receiveProgressRestore(channel)
                    }
                    else -> {
                        Log.w(TAG, "Ignoring unknown channel path: $path")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                Log.e(TAG, "Channel handling failed for $path", err)
            } finally {
                withContext(NonCancellable) {
                    try {
                        Wearable.getChannelClient(applicationContext).close(channel).await()
                    } catch (_: Exception) {
                        // Best-effort channel cleanup
                    }
                }
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == CityPackTransferProtocol.BACKUP_REQUEST_MESSAGE_PATH) {
            serviceScope.launch {
                exportProgressBackupToPhone(messageEvent.sourceNodeId)
            }
        }
    }

    private suspend fun receiveCityPackFile(channel: ChannelClient.Channel, rawName: String) {
        val safeName = CityPackTransferProtocol.sanitizeTransferFilename(rawName)
        if (safeName == null) {
            Log.w(TAG, "Rejected unsafe transfer filename: $rawName")
            return
        }
        val maxBytes = CityPackTransferProtocol.maxBytesForFilename(safeName)
        val dao = AppDatabase.getInstance(applicationContext).minimapDao()
        val mapsDir = CityPackLoader(applicationContext, dao).mapsDirectory()
        val tempFile = File(mapsDir, "$safeName.tmp")
        val targetFile = File(mapsDir, safeName)

        var totalBytes = 0L
        val input = Wearable.getChannelClient(applicationContext).getInputStream(channel).await()
        input.use { stream ->
            FileOutputStream(tempFile).use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        tempFile.delete()
                        Log.w(TAG, "Aborted oversized transfer $safeName (> $maxBytes B)")
                        return
                    }
                    out.write(buf, 0, read)
                }
                out.fd.sync()
            }
        }

        if (totalBytes <= 0L) {
            tempFile.delete()
            return
        }
        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
        Log.i(TAG, "Received city pack file $safeName ($totalBytes B)")
        TrackingStateBus.emitCityPackSynced()
    }

    private suspend fun exportProgressBackupToPhone(phoneNodeId: String) {
        try {
            val dao = AppDatabase.getInstance(applicationContext).minimapDao()
            val visitedCells = dao.getAllVisitedCells()
            val discoveredPois = dao.observeAllPois().first()
                .filter { it.discovered }
                .associate { it.id to (it.discoveredAt ?: System.currentTimeMillis()) }

            val payload = ProgressBackupPayload(
                visitedCells = visitedCells,
                discoveredPois = discoveredPois,
            )
            val encoded = ProgressBackupCodec.encode(payload)

            val channelClient = Wearable.getChannelClient(applicationContext)
            val channel = channelClient
                .openChannel(phoneNodeId, CityPackTransferProtocol.BACKUP_EXPORT_CHANNEL_PATH)
                .await()
            try {
                channelClient.getOutputStream(channel).await().use { out ->
                    out.write(encoded)
                    out.flush()
                }
                Log.i(TAG, "Exported progress backup (${visitedCells.size} cells, ${discoveredPois.size} POIs)")
            } finally {
                withContext(NonCancellable) {
                    try {
                        channelClient.close(channel).await()
                    } catch (_: Exception) {
                        // Best-effort channel cleanup
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            Log.e(TAG, "Failed exporting progress backup to phone", err)
        }
    }

    private suspend fun receiveProgressRestore(channel: ChannelClient.Channel) {
        val input = Wearable.getChannelClient(applicationContext).getInputStream(channel).await()
        val buffer = ByteArrayOutputStream()
        input.use { stream ->
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(chunk)
                if (read <= 0) break
                total += read
                if (total > CityPackTransferProtocol.MAX_BACKUP_BYTES) {
                    Log.w(TAG, "Rejected oversized progress backup (> ${CityPackTransferProtocol.MAX_BACKUP_BYTES} B)")
                    return
                }
                buffer.write(chunk, 0, read)
            }
        }

        val payload = ProgressBackupCodec.decode(buffer.toByteArray())
        val dao = AppDatabase.getInstance(applicationContext).minimapDao()
        if (payload.visitedCells.isNotEmpty()) {
            payload.visitedCells.chunked(500).forEach { batch ->
                dao.insertVisitedCells(batch)
            }
        }
        for ((poiId, ts) in payload.discoveredPois) {
            dao.markPoiDiscovered(poiId, ts)
        }
        TrackingStateBus.emitProgressReset()
        Log.i(TAG, "Restored progress backup (${payload.visitedCells.size} cells, ${payload.discoveredPois.size} POIs)")
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CityPackReceiver"
    }
}

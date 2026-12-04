package com.ntwey.minimap.phone

import android.util.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Receives exploration progress backups streamed from the watch on `/minimap/backup/export` (F9).
 */
class PhoneBackupReceiverService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != PhoneWearProtocol.BACKUP_EXPORT_CHANNEL_PATH) return
        serviceScope.launch {
            try {
                val backupsDir = PhoneWearProtocol.backupsDirectory(applicationContext)
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val tempFile = File(backupsDir, "minimap_backup_$stamp.tmp")
                val targetFile = File(backupsDir, "minimap_backup_$stamp.json")

                var total = 0L
                val input = Wearable.getChannelClient(applicationContext).getInputStream(channel).await()
                input.use { src ->
                    FileOutputStream(tempFile).use { dst ->
                        val buf = ByteArray(8 * 1024)
                        while (true) {
                            val read = src.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > PhoneWearProtocol.MAX_BACKUP_BYTES) {
                                tempFile.delete()
                                Log.w(TAG, "Aborted oversized backup export (> ${PhoneWearProtocol.MAX_BACKUP_BYTES} B)")
                                return@launch
                            }
                            dst.write(buf, 0, read)
                        }
                        dst.fd.sync()
                    }
                }
                if (total > 0L) {
                    if (!tempFile.renameTo(targetFile)) {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }
                    PhoneWearProtocol.emitBackupSaved(targetFile)
                    Log.i(TAG, "Saved watch backup ${targetFile.name} ($total B)")
                } else {
                    tempFile.delete()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                Log.e(TAG, "Failed receiving backup from watch", err)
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

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhoneBackupReceiver"
    }
}

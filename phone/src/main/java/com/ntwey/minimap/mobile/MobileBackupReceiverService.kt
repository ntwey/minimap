package com.ntwey.minimap.mobile

import android.util.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Receives exploration progress backups streamed from the watch on `/minimap/backup/export` (F9).
 */
class MobileBackupReceiverService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != MobileWearProtocol.BACKUP_EXPORT_CHANNEL_PATH) return
        serviceScope.launch {
            try {
                val backupsDir = MobileWearProtocol.backupsDirectory(applicationContext)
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
                            if (total > MobileWearProtocol.MAX_BACKUP_BYTES) {
                                tempFile.delete()
                                Log.w(TAG, "Aborted oversized backup export (> ${MobileWearProtocol.MAX_BACKUP_BYTES} B)")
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
                    MobileWearProtocol.emitBackupSaved(targetFile)
                    Log.i(TAG, "Saved watch backup ${targetFile.name} ($total B)")
                } else {
                    tempFile.delete()
                }
            } catch (err: Exception) {
                Log.e(TAG, "Failed receiving backup from watch", err)
            } finally {
                runCatching { Wearable.getChannelClient(applicationContext).close(channel).await() }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MobileBackupReceiver"
    }
}

package com.ntwey.minimap.mobile

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class CompanionUiState(
    val connectedWatch: ConnectedWatchNode? = null,
    val isBusy: Boolean = false,
    val activeTransferFile: String? = null,
    val transferProgress: Float = 0f,
    val statusMessage: String? = null,
    val savedBackups: List<File> = emptyList(),
)

class CompanionViewModel(application: Application) : AndroidViewModel(application) {

    private val syncClient = WearSyncClient(application)

    private val _uiState = MutableStateFlow(CompanionUiState())
    val uiState: StateFlow<CompanionUiState> = _uiState.asStateFlow()

    init {
        refreshWatches()
        refreshSavedBackups()
        viewModelScope.launch {
            MobileWearProtocol.backupSaved.collect { file ->
                refreshSavedBackups()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        statusMessage = "Saved backup ${file.name} (${file.length() / 1024} KB)",
                    )
                }
            }
        }
    }

    fun refreshWatches() {
        viewModelScope.launch {
            try {
                val watches = syncClient.findConnectedWatches()
                _uiState.update { it.copy(connectedWatch = watches.firstOrNull()) }
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(
                        connectedWatch = null,
                        statusMessage = "Watch lookup failed: ${err.message}",
                    )
                }
            }
        }
    }

    fun refreshSavedBackups() {
        viewModelScope.launch {
            val files = withContext(Dispatchers.IO) {
                MobileWearProtocol.backupsDirectory(getApplication())
                    .listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
            }
            _uiState.update { it.copy(savedBackups = files) }
        }
    }

    fun sendCityPackFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val watch = _uiState.value.connectedWatch
        if (watch == null) {
            _uiState.update { it.copy(statusMessage = "Connect your Pixel Watch 3 first.") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessage = null) }
            var transferred = 0
            try {
                for (uri in uris) {
                    val (rawName, size) = withContext(Dispatchers.IO) {
                        syncClient.resolveDisplayNameAndSize(uri)
                    }
                    val safeName = rawName?.let { MobileWearProtocol.sanitizeCityPackFilename(it) }
                    if (safeName == null) {
                        _uiState.update {
                            it.copy(statusMessage = "Skipped unsupported file: ${rawName ?: uri.lastPathSegment}")
                        }
                        continue
                    }
                    _uiState.update {
                        it.copy(activeTransferFile = safeName, transferProgress = 0f)
                    }
                    syncClient.sendCityPackUri(
                        nodeId = watch.id,
                        uri = uri,
                        filename = safeName,
                        expectedBytes = size,
                        onProgress = { p ->
                            _uiState.update { it.copy(transferProgress = p) }
                        },
                    )
                    transferred++
                }
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        activeTransferFile = null,
                        transferProgress = 0f,
                        statusMessage = "Transferred $transferred file(s) to ${watch.displayName}!",
                    )
                }
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        activeTransferFile = null,
                        transferProgress = 0f,
                        statusMessage = "Transfer failed: ${err.message}",
                    )
                }
            }
        }
    }

    fun requestBackupFromWatch() {
        val watch = _uiState.value.connectedWatch
        if (watch == null) {
            _uiState.update { it.copy(statusMessage = "Connect your Pixel Watch 3 first.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessage = "Requesting backup from ${watch.displayName}…") }
            try {
                syncClient.requestBackupFromWatch(watch.id)
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(isBusy = false, statusMessage = "Backup request failed: ${err.message}")
                }
            }
        }
    }

    fun restoreBackupToWatch(file: File) {
        val watch = _uiState.value.connectedWatch
        if (watch == null) {
            _uiState.update { it.copy(statusMessage = "Connect your Pixel Watch 3 first.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessage = "Restoring ${file.name}…") }
            try {
                syncClient.restoreBackupFileToWatch(watch.id, file)
                _uiState.update {
                    it.copy(isBusy = false, statusMessage = "Restored ${file.name} to ${watch.displayName}!")
                }
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(isBusy = false, statusMessage = "Restore failed: ${err.message}")
                }
            }
        }
    }
}

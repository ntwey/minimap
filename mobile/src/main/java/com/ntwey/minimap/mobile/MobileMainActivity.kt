package com.ntwey.minimap.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

private val GoldAccent = Color(0xFFE8B949)
private val TealAccent = Color(0xFF5EEAD4)
private val SurfaceDark = Color(0xFF141920)
private val MutedSlate = Color(0xFF94A3B8)

class MobileMainActivity : ComponentActivity() {

    private val viewModel: CompanionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = GoldAccent,
                    onPrimary = Color.Black,
                    secondary = TealAccent,
                    background = Color.Black,
                    surface = SurfaceDark,
                )
            ) {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                CompanionScreen(
                    state = state,
                    onRefreshWatches = viewModel::refreshWatches,
                    onSendFiles = viewModel::sendCityPackFiles,
                    onBackupWatch = viewModel::requestBackupFromWatch,
                    onRestoreBackup = viewModel::restoreBackupToWatch,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshWatches()
        viewModel.refreshSavedBackups()
    }
}

@Composable
private fun CompanionScreen(
    state: CompanionUiState,
    onRefreshWatches: () -> Unit,
    onSendFiles: (List<android.net.Uri>) -> Unit,
    onBackupWatch: () -> Unit,
    onRestoreBackup: (java.io.File) -> Unit,
) {
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            onSendFiles(uris)
        }
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(horizontal = 20.dp, vertical = 24.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.mobile_app_name),
                    color = GoldAccent,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.mobile_subtitle),
                    color = MutedSlate,
                    fontSize = 13.sp,
                )
            }
        }

        // Connected Pixel Watch 3 status card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    val watch = state.connectedWatch
                    Text(
                        text = if (watch != null) {
                            stringResource(R.string.mobile_watch_connected, watch.displayName)
                        } else {
                            stringResource(R.string.mobile_watch_disconnected)
                        },
                        color = if (watch != null) TealAccent else MutedSlate,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = onRefreshWatches) {
                        Text(text = stringResource(R.string.mobile_refresh), color = GoldAccent)
                    }
                }
            }
        }

        // City-pack transfer card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mobile_section_city_pack),
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.mobile_city_pack_hint),
                        color = MutedSlate,
                        fontSize = 13.sp,
                    )
                    state.activeTransferFile?.let { fileName ->
                        val pct = (state.transferProgress * 100f).roundToInt()
                        Text(
                            text = stringResource(R.string.mobile_transferring, fileName, pct),
                            color = GoldAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        LinearProgressIndicator(
                            progress = { state.transferProgress },
                            color = GoldAccent,
                            trackColor = Color(0xFF253040),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Button(
                        enabled = !state.isBusy && state.connectedWatch != null,
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GoldAccent,
                            contentColor = Color.Black,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.mobile_pick_files),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        // Progress backup & restore card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mobile_section_backup),
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.mobile_backup_hint),
                        color = MutedSlate,
                        fontSize = 13.sp,
                    )
                    OutlinedButton(
                        enabled = !state.isBusy && state.connectedWatch != null,
                        onClick = onBackupWatch,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(R.string.mobile_backup_now), color = TealAccent)
                    }
                }
            }
        }

        state.statusMessage?.let { msg ->
            item {
                Text(
                    text = msg,
                    color = GoldAccent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        if (state.savedBackups.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.mobile_no_backups),
                    color = MutedSlate,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        } else {
            items(state.savedBackups, key = { it.name }) { backupFile ->
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = backupFile.name,
                                color = Color.White,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${(backupFile.length() / 1024L).coerceAtLeast(1L)} KB",
                                color = MutedSlate,
                                fontSize = 11.sp,
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedButton(
                            enabled = !state.isBusy && state.connectedWatch != null,
                            onClick = { onRestoreBackup(backupFile) },
                        ) {
                            Text(text = stringResource(R.string.mobile_restore), color = GoldAccent)
                        }
                    }
                }
            }
        }
    }
}

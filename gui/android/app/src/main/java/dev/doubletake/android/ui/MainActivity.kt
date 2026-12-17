package dev.doubletake.android.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.MirrorState

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                DoubletakeApp(viewModel = viewModel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DoubletakeApp(viewModel: MainViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.onMediaProjectionResult(result.resultCode, data)
        }
    }

    val startProjection: () -> Unit = {
        val target = viewModel.resolveTargetReceiver()
        if (target != null) {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        startProjection()
    }

    val requestStartMirror: () -> Unit = {
        val needed = mutableListOf<String>()
        if (state.options.enableAudio &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startProjection()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Doubletake AirPlay") },
                actions = {
                    IconButton(onClick = { viewModel.startDiscovery() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Scan Receivers")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusCard(
                state = state,
                onStart = requestStartMirror,
                onStop = { viewModel.stopMirroring() },
            )

            ReceiversCard(
                receivers = state.receivers,
                selected = state.selectedReceiver,
                manualHost = state.manualHost,
                manualPort = state.manualPort,
                onSelect = viewModel::selectReceiver,
                onManualHostChange = viewModel::updateManualHost,
                onManualPortChange = viewModel::updateManualPort,
            )

            SettingsCard(
                state = state,
                onUpdateOptions = viewModel::updateOptions,
                onVolumeChange = viewModel::setVolumeDb,
            )

            LogsCard(
                showLogs = state.showLogs,
                logs = state.logs,
                onToggle = viewModel::toggleLogs,
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    state.credentialPrompt?.let { prompt ->
        var secret by remember(prompt.sequence) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { viewModel.cancelCredentialPrompt() },
            title = {
                Text(if (prompt.kind == "password") "输入接收端密码" else "输入屏幕配对 PIN")
            },
            text = {
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    singleLine = true,
                    label = { Text(if (prompt.kind == "password") "Password" else "PIN Code") },
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.submitCredential(secret) },
                    enabled = secret.isNotBlank(),
                ) {
                    Text("确认")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelCredentialPrompt() }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun StatusCard(
    state: MainUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val active = state.mirrorState != MirrorState.IDLE && state.mirrorState != MirrorState.ERROR
    val hasTarget = state.manualHost.isNotBlank() || state.selectedReceiver != null
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "状态: ${state.mirrorState.name}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(text = state.statusDetail, style = MaterialTheme.typography.bodyMedium)
            state.stats?.let { s ->
                Text(
                    text = "${s.width}x${s.height} @ ${s.fps}fps | ${s.codec.uppercase()} | ${s.bitrateKbps} kbps" +
                        if (s.estimatedBandwidthKbps > 0) " (BW ${s.estimatedBandwidthKbps} kbps)" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onStart,
                    enabled = !active && hasTarget,
                ) {
                    Icon(Icons.Default.Cast, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("开始投屏")
                }
                if (active) {
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("停止")
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiversCard(
    receivers: List<AirPlayReceiver>,
    selected: AirPlayReceiver?,
    manualHost: String,
    manualPort: String,
    onSelect: (AirPlayReceiver) -> Unit,
    onManualHostChange: (String) -> Unit,
    onManualPortChange: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("AirPlay 接收设备 (${receivers.size})", style = MaterialTheme.typography.titleMedium)
            if (receivers.isEmpty()) {
                Text(
                    "正在扫描局域网接收端，或可在下方手动输入 IP 地址。",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                receivers.forEach { dev ->
                    val isSelected = selected?.stableKey == dev.stableKey && manualHost.isBlank()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onManualHostChange("")
                                onSelect(dev)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = {
                                onManualHostChange("")
                                onSelect(dev)
                            },
                        )
                        Column {
                            Text(dev.name.ifBlank { dev.host }, fontWeight = FontWeight.Medium)
                            Text(
                                "${dev.host}:${dev.port}" + if (dev.model.isNotBlank()) " · ${dev.model}" else "",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = manualHost,
                    onValueChange = onManualHostChange,
                    label = { Text("手动 IP") },
                    singleLine = true,
                    modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    value = manualPort,
                    onValueChange = onManualPortChange,
                    label = { Text("端口") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SettingsCard(
    state: MainUiState,
    onUpdateOptions: ((dev.doubletake.android.model.MirrorOptions) -> dev.doubletake.android.model.MirrorOptions) -> Unit,
    onVolumeChange: (Float) -> Unit,
) {
    val opts = state.options
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("投屏参数", style = MaterialTheme.typography.titleMedium)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = opts.width == 1280,
                    onClick = { onUpdateOptions { it.copy(width = 1280, height = 720) } },
                    label = { Text("720p") },
                )
                FilterChip(
                    selected = opts.width == 1920,
                    onClick = { onUpdateOptions { it.copy(width = 1920, height = 1080) } },
                    label = { Text("1080p") },
                )
                FilterChip(
                    selected = opts.fps == 30,
                    onClick = { onUpdateOptions { it.copy(fps = 30) } },
                    label = { Text("30 FPS") },
                )
                FilterChip(
                    selected = opts.fps == 60,
                    onClick = { onUpdateOptions { it.copy(fps = 60) } },
                    label = { Text("60 FPS") },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = opts.codec == "h264",
                    onClick = { onUpdateOptions { it.copy(codec = "h264") } },
                    label = { Text("H.264") },
                )
                FilterChip(
                    selected = opts.codec == "hevc",
                    onClick = { onUpdateOptions { it.copy(codec = "hevc") } },
                    label = { Text("HEVC") },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("系统音频内录 (ALAC)")
                Switch(
                    checked = opts.enableAudio,
                    onCheckedChange = { enabled -> onUpdateOptions { it.copy(enableAudio = enabled) } },
                )
            }

            Column {
                Text("接收端音量: ${state.volumeDb.toInt()} dB", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = state.volumeDb,
                    onValueChange = onVolumeChange,
                    valueRange = -30f..0f,
                )
            }
        }
    }
}

@Composable
private fun LogsCard(
    showLogs: Boolean,
    logs: List<String>,
    onToggle: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("运行日志 (${logs.size})", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = onToggle) {
                    Text(if (showLogs) "收起" else "展开")
                }
            }
            if (showLogs) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                ) {
                    items(logs.takeLast(80)) { line ->
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                        )
                    }
                }
            }
        }
    }
}

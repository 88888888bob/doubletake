package dev.doubletake.android.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.ListAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.doubletake.android.R
import dev.doubletake.android.capture.CameraLocalPreview
import dev.doubletake.android.model.AudioSourceMode
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.VideoSourceMode
import dev.doubletake.android.ui.theme.DoubletakeColors
import dev.doubletake.android.ui.theme.DoubletakeTheme

private enum class AppTab(val label: String, val icon: ImageVector) {
    CAST("投屏", Icons.Default.Cast),
    SETTINGS("设置", Icons.Default.Settings),
    LOGS("日志", Icons.Default.ListAlt),
}

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DoubletakeTheme {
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
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentTab by rememberSaveable { mutableStateOf(AppTab.CAST) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var isAppResumed by remember { mutableStateOf(true) }
    var previewActive by remember { mutableStateOf(false) }
    var previewStatusText by remember { mutableStateOf("等待摄像头就绪") }

    val localPreview = remember(context) {
        CameraLocalPreview(context) { active, text ->
            previewActive = active
            previewStatusText = text
        }
    }

    DisposableEffect(lifecycleOwner, localPreview) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isAppResumed = true
                    hasCameraPermission = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.CAMERA,
                    ) == PackageManager.PERMISSION_GRANTED
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isAppResumed = false
                    localPreview.stopBlocking()
                    previewActive = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            localPreview.stopBlocking()
        }
    }

    val previewPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            viewModel.refreshCameras()
        } else {
            Toast.makeText(context, "未授予相机权限，无法开启本地预览", Toast.LENGTH_SHORT).show()
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.onMediaProjectionResult(result.resultCode, data)
        }
    }

    val launchScreenOrCameraAfterPermission: () -> Unit = {
        hasCameraPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val target = viewModel.resolveTargetReceiver()
        if (target != null) {
            if (state.options.videoSourceMode == VideoSourceMode.CAMERA) {
                if (hasCameraPermission) {
                    // Release local preview camera device synchronously before starting foreground cast.
                    localPreview.stopBlocking()
                    previewActive = false
                    previewStatusText = "投屏中，已暂停本地预览（优先保障投屏）"
                    viewModel.refreshCameras()
                    viewModel.startCameraMirroring()
                } else {
                    Toast.makeText(context, "需要相机权限才能使用摄像头投屏", Toast.LENGTH_SHORT).show()
                }
            } else {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mgr.createScreenCaptureIntent())
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        launchScreenOrCameraAfterPermission()
    }

    val requestStartMirror: () -> Unit = {
        val needed = mutableListOf<String>()
        if (state.options.videoSourceMode == VideoSourceMode.CAMERA &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        val audioMode = state.options.effectiveAudioSourceMode
        if (audioMode != AudioSourceMode.NONE &&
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
            launchScreenOrCameraAfterPermission()
        }
    }

    val statusDotColor = when (state.mirrorState) {
        MirrorState.IDLE -> DoubletakeColors.StatusIdle
        MirrorState.CONNECTING -> DoubletakeColors.StatusConnecting
        MirrorState.PIN_REQUIRED -> DoubletakeColors.StatusPinRequired
        MirrorState.STREAMING -> DoubletakeColors.StatusStreaming
        MirrorState.ERROR -> DoubletakeColors.StatusError
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.app_logo),
                            contentDescription = "Doubletake Logo",
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(6.dp)),
                        )
                        Text("Doubletake AirPlay", fontWeight = FontWeight.Bold)
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusDotColor),
                        )
                    }
                },
                actions = {
                    if (currentTab == AppTab.CAST) {
                        IconButton(onClick = { viewModel.startDiscovery() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "扫描设备")
                        }
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = currentTab == tab,
                        onClick = {
                            if (tab != AppTab.CAST) {
                                localPreview.stopBlocking()
                                previewActive = false
                            }
                            currentTab = tab
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (currentTab) {
                AppTab.CAST -> CastScreen(
                    state = state,
                    hasCameraPermission = hasCameraPermission,
                    isAppResumed = isAppResumed,
                    localPreview = localPreview,
                    previewActive = previewActive,
                    previewStatusText = previewStatusText,
                    onRequestCameraPermission = {
                        previewPermissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onToggleCameraPreview = viewModel::toggleCameraPreview,
                    onToggleCameraPreviewMirrored = viewModel::toggleCameraPreviewMirrored,
                    onRotateCameraLeft = viewModel::rotateCameraCounterClockwise,
                    onRotateCameraRight = viewModel::rotateCameraClockwise,
                    onStartCast = requestStartMirror,
                    onStopCast = viewModel::stopMirroring,
                    onReopenCredential = viewModel::reopenCredentialPrompt,
                    onVideoSourceChange = viewModel::updateVideoSourceMode,
                    onSelectCamera = viewModel::updateCameraId,
                    onSwitchNextCamera = viewModel::switchToNextCamera,
                    onRefreshCameras = viewModel::refreshCameras,
                    onAudioSourceChange = viewModel::updateAudioSourceMode,
                    onVolumePercentChange = viewModel::setVolumePercent,
                    onMute = viewModel::mute,
                    onUnmute = viewModel::unmute,
                    onSearchQueryChange = viewModel::updateSearchQuery,
                    onSelectReceiver = viewModel::selectReceiver,
                    onToggleFavorite = viewModel::toggleFavorite,
                    onRenameReceiver = viewModel::openRenameDialog,
                    onPreviousReceiverPage = viewModel::previousReceiverPage,
                    onNextReceiverPage = viewModel::nextReceiverPage,
                    onManualHostChange = viewModel::updateManualHost,
                    onManualPortChange = viewModel::updateManualPort,
                )

                AppTab.SETTINGS -> SettingsScreen(
                    options = state.options,
                    onUpdateOptions = viewModel::updateOptions,
                    onResetSettings = viewModel::resetSettings,
                )

                AppTab.LOGS -> LogsTabContent(viewModel = viewModel)
            }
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

    state.renamingReceiver?.let { item ->
        var aliasText by remember(item.receiver.stableKey) {
            mutableStateOf(item.alias.ifBlank { item.receiver.name })
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissRenameDialog() },
            title = { Text("重命名设备") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "原设备名：${item.receiver.name.ifBlank { item.receiver.host }}（留空可恢复默认名）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = aliasText,
                        onValueChange = { aliasText = it },
                        singleLine = true,
                        label = { Text("自定义显示名称") },
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmRenameDevice(item.receiver, aliasText) },
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissRenameDialog() }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun LogsTabContent(viewModel: MainViewModel) {
    val logs by viewModel.logs.collectAsState()
    LogsScreen(
        logs = logs,
        onClearLogs = viewModel::clearLogs,
        onExportLogsText = viewModel::exportLogsText,
    )
}

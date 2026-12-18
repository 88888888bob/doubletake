package dev.doubletake.android.ui

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RotateLeft
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.doubletake.android.capture.CameraLocalPreview
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.AudioSourceMode
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.VideoSourceMode
import dev.doubletake.android.ui.theme.DoubletakeColors
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun CastScreen(
    state: MainUiState,
    hasCameraPermission: Boolean,
    isAppResumed: Boolean,
    localPreview: CameraLocalPreview,
    previewActive: Boolean,
    previewStatusText: String,
    onRequestCameraPermission: () -> Unit,
    onToggleCameraPreview: () -> Unit,
    onToggleCameraPreviewMirrored: () -> Unit,
    onRotateCameraLeft: () -> Unit,
    onRotateCameraRight: () -> Unit,
    onStartCast: () -> Unit,
    onStopCast: () -> Unit,
    onReopenCredential: () -> Unit,
    onVideoSourceChange: (VideoSourceMode) -> Unit,
    onSelectCamera: (String) -> Unit,
    onSwitchNextCamera: () -> Unit,
    onRefreshCameras: () -> Unit,
    onAudioSourceChange: (AudioSourceMode) -> Unit,
    onVolumePercentChange: (Int) -> Unit,
    onMute: () -> Unit,
    onUnmute: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSelectReceiver: (AirPlayReceiver) -> Unit,
    onToggleFavorite: (AirPlayReceiver) -> Unit,
    onRenameReceiver: (ReceiverListItem) -> Unit,
    onPreviousReceiverPage: () -> Unit,
    onNextReceiverPage: () -> Unit,
    onManualHostChange: (String) -> Unit,
    onManualPortChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = state.mirrorState != MirrorState.IDLE && state.mirrorState != MirrorState.ERROR
    val isCameraMode = state.options.videoSourceMode == VideoSourceMode.CAMERA

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SessionStatusCard(
            state = state,
            active = active,
            onStart = onStartCast,
            onStop = onStopCast,
            onReopenCredential = onReopenCredential,
        )

        CaptureSourceCard(
            state = state,
            active = active,
            onVideoSourceChange = onVideoSourceChange,
            onSelectCamera = onSelectCamera,
            onRefreshCameras = onRefreshCameras,
            onAudioSourceChange = onAudioSourceChange,
        )

        if (isCameraMode) {
            CameraLocalPreviewCard(
                state = state,
                active = active,
                hasCameraPermission = hasCameraPermission,
                isAppResumed = isAppResumed,
                localPreview = localPreview,
                previewActive = previewActive,
                previewStatusText = previewStatusText,
                onRequestCameraPermission = onRequestCameraPermission,
                onTogglePreview = onToggleCameraPreview,
                onToggleMirrored = onToggleCameraPreviewMirrored,
                onRotateLeft = onRotateCameraLeft,
                onRotateRight = onRotateCameraRight,
                onSwitchCamera = onSwitchNextCamera,
            )
        }

        AudioControlCard(
            volumePercent = state.volumePercent,
            isMuted = state.isMuted,
            onVolumePercentChange = onVolumePercentChange,
            onMute = onMute,
            onUnmute = onUnmute,
        )

        ReceiversCard(
            pagedReceivers = state.pagedReceivers,
            totalFilteredCount = state.filteredReceivers.size,
            totalDiscoveredCount = state.receivers.size,
            currentPage = state.receiverPage,
            totalPages = state.receiverTotalPages,
            pageSize = RECEIVER_PAGE_SIZE,
            isScanning = state.isScanning,
            searchQuery = state.deviceSearchQuery,
            selectedReceiverKey = state.selectedReceiver?.stableKey,
            manualHost = state.manualHost,
            manualPort = state.manualPort,
            onSearchQueryChange = onSearchQueryChange,
            onSelectReceiver = onSelectReceiver,
            onToggleFavorite = onToggleFavorite,
            onRenameReceiver = onRenameReceiver,
            onPreviousPage = onPreviousReceiverPage,
            onNextPage = onNextReceiverPage,
            onManualHostChange = onManualHostChange,
            onManualPortChange = onManualPortChange,
        )

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionStatusCard(
    state: MainUiState,
    active: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReopenCredential: () -> Unit,
) {
    val hasTarget = state.manualHost.isNotBlank() || state.selectedReceiver != null
    val statusColor = when (state.mirrorState) {
        MirrorState.IDLE -> DoubletakeColors.StatusIdle
        MirrorState.CONNECTING -> DoubletakeColors.StatusConnecting
        MirrorState.PIN_REQUIRED -> DoubletakeColors.StatusPinRequired
        MirrorState.STREAMING -> DoubletakeColors.StatusStreaming
        MirrorState.ERROR -> DoubletakeColors.StatusError
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Text(
                        text = state.mirrorState.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (state.activeTargetName.isNotBlank() && active) {
                    Surface(
                        color = statusColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            text = state.activeTargetName,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Text(
                text = state.statusDetail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            state.stats?.let { s ->
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatBadge("${s.width}×${s.height}")
                    StatBadge("${s.fps} FPS")
                    StatBadge(s.codec.uppercase())
                    StatBadge("${s.bitrateKbps} kbps")
                    if (s.estimatedBandwidthKbps > 0) {
                        StatBadge("BW ${s.estimatedBandwidthKbps} kbps")
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onStart,
                    enabled = !active && hasTarget &&
                        (state.options.videoSourceMode == VideoSourceMode.SCREEN || state.cameras.isNotEmpty()),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = if (state.options.videoSourceMode == VideoSourceMode.CAMERA) {
                            Icons.Default.Videocam
                        } else {
                            Icons.Default.Cast
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.options.videoSourceMode == VideoSourceMode.CAMERA) "开始摄像头投屏" else "开始屏幕投屏")
                }

                if (active) {
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("停止")
                    }
                }
            }

            if (state.mirrorState == MirrorState.PIN_REQUIRED) {
                FilledTonalButton(
                    onClick = onReopenCredential,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("输入密码 / 配对 PIN")
                }
            }
        }
    }
}

@Composable
private fun StatBadge(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CameraLocalPreviewCard(
    state: MainUiState,
    active: Boolean,
    hasCameraPermission: Boolean,
    isAppResumed: Boolean,
    localPreview: CameraLocalPreview,
    previewActive: Boolean,
    previewStatusText: String,
    onRequestCameraPermission: () -> Unit,
    onTogglePreview: () -> Unit,
    onToggleMirrored: () -> Unit,
    onRotateLeft: () -> Unit,
    onRotateRight: () -> Unit,
    onSwitchCamera: () -> Unit,
) {
    val selectedCamera = state.cameras.firstOrNull { it.id == state.options.cameraId }
        ?: state.cameras.firstOrNull()
    val shouldRunPreview = !active &&
        state.isCameraPreviewEnabled &&
        hasCameraPermission &&
        isAppResumed &&
        selectedCamera != null

    var availableTextureView by remember { mutableStateOf<TextureView?>(null) }
    var surfaceAvailableCount by remember { mutableStateOf(0) }
    val latestMirrored by rememberUpdatedState(state.isCameraPreviewMirrored)
    val latestRotationDeg by rememberUpdatedState(state.options.cameraRotationDegrees)

    DisposableEffect(Unit) {
        onDispose {
            localPreview.stopBlocking()
        }
    }

    LaunchedEffect(
        shouldRunPreview,
        selectedCamera?.id,
        surfaceAvailableCount,
    ) {
        val tv = availableTextureView
        if (!shouldRunPreview || tv == null || !tv.isAvailable || selectedCamera == null) {
            localPreview.stopBlocking()
            return@LaunchedEffect
        }
        // Delay slightly so previous CameraDevice (e.g. from ending cast or switching lens) settles cleanly.
        delay(250)
        localPreview.start(
            cameraId = selectedCamera.id,
            cameraLabel = selectedCamera.label,
            textureView = tv,
            mirrored = state.isCameraPreviewMirrored,
            userRotationDegrees = state.options.cameraRotationDegrees,
        )
    }

    LaunchedEffect(
        state.isCameraPreviewMirrored,
        state.options.cameraRotationDegrees,
        previewActive,
    ) {
        val tv = availableTextureView
        if (shouldRunPreview && previewActive && tv != null && tv.isAvailable) {
            localPreview.updateTransform(
                textureView = tv,
                mirrored = state.isCameraPreviewMirrored,
                userRotationDegrees = state.options.cameraRotationDegrees,
            )
        }
    }

    val headerStatus = when {
        active -> "投屏中，已暂停本地预览（优先保障投屏）"
        !state.isCameraPreviewEnabled -> "本地预览已关闭"
        !hasCameraPermission -> "需要相机权限以开启本地预览"
        selectedCamera == null -> "未检测到可用摄像头"
        !isAppResumed -> "页面已暂停，已释放本地预览"
        else -> previewStatusText
    }
    val rotationDeg = state.options.cameraRotationDegrees

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = headerStatus,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                if (rotationDeg != 0) {
                    StatBadge("已旋转 ${rotationDeg}°")
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onRotateLeft,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Default.RotateLeft, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("逆时针")
                }
                OutlinedButton(
                    onClick = onRotateRight,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Default.RotateRight, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("顺时针")
                }
                FilterChip(
                    selected = state.isCameraPreviewMirrored,
                    onClick = onToggleMirrored,
                    enabled = !active,
                    leadingIcon = { Icon(Icons.Default.Flip, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("镜像") },
                )
                OutlinedButton(
                    onClick = onTogglePreview,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        imageVector = if (state.isCameraPreviewEnabled) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (state.isCameraPreviewEnabled) "关闭预览" else "开启预览")
                }
                if (active && state.cameras.size > 1) {
                    FilledTonalButton(
                        onClick = onSwitchCamera,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Default.Cameraswitch, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("切镜头")
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0F172A)),
                contentAlignment = Alignment.Center,
            ) {
                if (shouldRunPreview) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        availableTextureView = this@apply
                                        surfaceAvailableCount += 1
                                    }

                                    override fun onSurfaceTextureSizeChanged(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        localPreview.updateTransform(
                                            textureView = this@apply,
                                            mirrored = latestMirrored,
                                            userRotationDegrees = latestRotationDeg,
                                        )
                                    }

                                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                        if (availableTextureView === this@apply) {
                                            availableTextureView = null
                                        }
                                        localPreview.stopBlocking()
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                                }
                            }
                        },
                    )
                }

                if (!shouldRunPreview || !previewActive) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(16.dp),
                    ) {
                        Text(
                            text = headerStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFCBD5E1),
                            textAlign = TextAlign.Center,
                        )
                        if (!active && state.isCameraPreviewEnabled && !hasCameraPermission) {
                            FilledTonalButton(
                                onClick = onRequestCameraPermission,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("授予相机权限")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptureSourceCard(
    state: MainUiState,
    active: Boolean,
    onVideoSourceChange: (VideoSourceMode) -> Unit,
    onSelectCamera: (String) -> Unit,
    onRefreshCameras: () -> Unit,
    onAudioSourceChange: (AudioSourceMode) -> Unit,
) {
    val opts = state.options
    val isCameraMode = opts.videoSourceMode == VideoSourceMode.CAMERA

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("采集源配置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (isCameraMode) {
                    IconButton(onClick = onRefreshCameras) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新摄像头")
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "视频源" + if (active) "（投屏中不可切换模式）" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SegmentOptionButton(
                        selected = !isCameraMode,
                        enabled = !active,
                        icon = Icons.Default.Smartphone,
                        label = "屏幕投屏",
                        onClick = { onVideoSourceChange(VideoSourceMode.SCREEN) },
                        modifier = Modifier.weight(1f),
                    )
                    SegmentOptionButton(
                        selected = isCameraMode,
                        enabled = !active,
                        icon = Icons.Default.Videocam,
                        label = "摄像头投屏",
                        onClick = { onVideoSourceChange(VideoSourceMode.CAMERA) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (isCameraMode) {
                if (state.cameras.isEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.1f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "未检测到可用摄像头，请检查权限或点击右上角刷新",
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    var menuExpanded by remember { mutableStateOf(false) }
                    val selectedCam = state.cameras.firstOrNull { it.id == opts.cameraId } ?: state.cameras.first()
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(Icons.Default.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = selectedCam.label,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(if (active) "热切换" else "选择", style = MaterialTheme.typography.labelSmall)
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            state.cameras.forEach { cam ->
                                DropdownMenuItem(
                                    text = { Text(cam.label) },
                                    onClick = {
                                        menuExpanded = false
                                        onSelectCamera(cam.id)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "音频源 (ALAC)" + if (isCameraMode) " · 摄像头模式支持麦克风或禁用" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SegmentOptionButton(
                        selected = opts.effectiveAudioSourceMode == AudioSourceMode.SYSTEM,
                        enabled = !active && !isCameraMode,
                        icon = Icons.Default.VolumeUp,
                        label = "系统声音",
                        onClick = { onAudioSourceChange(AudioSourceMode.SYSTEM) },
                        modifier = Modifier.weight(1f),
                    )
                    SegmentOptionButton(
                        selected = opts.effectiveAudioSourceMode == AudioSourceMode.MICROPHONE,
                        enabled = !active,
                        icon = Icons.Default.Mic,
                        label = "麦克风",
                        onClick = { onAudioSourceChange(AudioSourceMode.MICROPHONE) },
                        modifier = Modifier.weight(1f),
                    )
                    SegmentOptionButton(
                        selected = opts.effectiveAudioSourceMode == AudioSourceMode.NONE,
                        enabled = !active,
                        icon = Icons.Default.MicOff,
                        label = "禁用",
                        onClick = { onAudioSourceChange(AudioSourceMode.NONE) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SegmentOptionButton(
    selected: Boolean,
    enabled: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when {
        selected -> MaterialTheme.colorScheme.primaryContainer
        !enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    }
    val contentColor = when {
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick),
        color = containerColor,
        shape = RoundedCornerShape(10.dp),
        border = border,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                color = contentColor,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AudioControlCard(
    volumePercent: Int,
    isMuted: Boolean,
    onVolumePercentChange: (Int) -> Unit,
    onMute: () -> Unit,
    onUnmute: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("接收端音量", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (isMuted) "已静音" else "$volumePercent%",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Slider(
                value = if (isMuted) 0f else volumePercent.toFloat(),
                onValueChange = { value -> onVolumePercentChange(value.roundToInt()) },
                valueRange = 0f..100f,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onMute,
                    enabled = !isMuted,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Default.VolumeOff, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("静音")
                }
                FilledTonalButton(
                    onClick = onUnmute,
                    enabled = isMuted,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Default.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("取消静音")
                }
            }
        }
    }
}

@Composable
private fun ReceiversCard(
    pagedReceivers: List<ReceiverListItem>,
    totalFilteredCount: Int,
    totalDiscoveredCount: Int,
    currentPage: Int,
    totalPages: Int,
    pageSize: Int,
    isScanning: Boolean,
    searchQuery: String,
    selectedReceiverKey: String?,
    manualHost: String,
    manualPort: String,
    onSearchQueryChange: (String) -> Unit,
    onSelectReceiver: (AirPlayReceiver) -> Unit,
    onToggleFavorite: (AirPlayReceiver) -> Unit,
    onRenameReceiver: (ReceiverListItem) -> Unit,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onManualHostChange: (String) -> Unit,
    onManualPortChange: (String) -> Unit,
) {
    val isManualBlank = manualHost.isBlank()

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "局域网 AirPlay 设备 ($totalFilteredCount)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (isScanning) {
                    Text(
                        text = "扫描中...",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("搜索别名、名称、型号或 IP") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(Icons.Default.Close, contentDescription = "清空搜索")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )

            if (totalFilteredCount == 0) {
                Text(
                    text = if (totalDiscoveredCount == 0) {
                        "暂未发现 AirPlay 设备，请点击右上角扫描或手动输入 IP。"
                    } else {
                        "没有匹配“${searchQuery}”的设备。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    pagedReceivers.forEach { item ->
                        key(item.receiver.stableKey) {
                            val dev = item.receiver
                            val isSelected = selectedReceiverKey == dev.stableKey && isManualBlank
                            ReceiverItemRow(
                                item = item,
                                isSelected = isSelected,
                                onSelect = {
                                    onManualHostChange("")
                                    onSelectReceiver(dev)
                                },
                                onToggleFavorite = { onToggleFavorite(dev) },
                                onRename = { onRenameReceiver(item) },
                            )
                        }
                    }
                }

                if (totalPages > 1 && pagedReceivers.isNotEmpty()) {
                    val rangeStart = currentPage * pageSize + 1
                    val rangeEnd = rangeStart + pagedReceivers.size - 1
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onPreviousPage,
                            enabled = currentPage > 0,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                            Text("上一页")
                        }

                        Text(
                            text = "第 ${currentPage + 1} / $totalPages 页 · $rangeStart-$rangeEnd / $totalFilteredCount",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp),
                        )

                        OutlinedButton(
                            onClick = onNextPage,
                            enabled = currentPage < totalPages - 1,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("下一页")
                            Spacer(Modifier.width(2.dp))
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            Text(
                text = "手动直连（填写后优先于上方列表选中项）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = manualHost,
                    onValueChange = onManualHostChange,
                    label = { Text("接收端 IP") },
                    placeholder = { Text("如 192.168.1.50") },
                    singleLine = true,
                    modifier = Modifier.weight(2f),
                    shape = RoundedCornerShape(12.dp),
                )
                OutlinedTextField(
                    value = manualPort,
                    onValueChange = onManualPortChange,
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                )
            }
        }
    }
}

@Composable
private fun ReceiverItemRow(
    item: ReceiverListItem,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRename: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onSelect),
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        },
        shape = RoundedCornerShape(12.dp),
        border = if (isSelected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isSelected,
                onClick = onSelect,
            )
            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = if (item.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = "收藏设备",
                    tint = if (item.isFavorite) {
                        DoubletakeColors.FavoriteGold
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FilledTonalIconButton(
                onClick = onRename,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = "重命名",
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

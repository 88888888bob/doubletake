package dev.doubletake.android.ui

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.doubletake.android.bridge.CredentialPrompt
import dev.doubletake.android.bridge.GoCoreBridge
import dev.doubletake.android.capture.CameraCatalog
import dev.doubletake.android.data.PersistedSettings
import dev.doubletake.android.data.SettingsStore
import dev.doubletake.android.discovery.NsdAirPlayDiscovery
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.AudioSourceMode
import dev.doubletake.android.model.CameraDeviceOption
import dev.doubletake.android.model.DEFAULT_VOLUME_PERCENT
import dev.doubletake.android.model.MUTE_VOLUME_DB
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.StreamStats
import dev.doubletake.android.model.VideoSourceMode
import dev.doubletake.android.model.volumePercentToDb
import dev.doubletake.android.service.MirrorForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

const val RECEIVER_PAGE_SIZE = 8

data class ReceiverListItem(
    val receiver: AirPlayReceiver,
    val displayName: String,
    val alias: String,
    val subtitle: String,
    val isFavorite: Boolean,
)

data class MainUiState(
    val receivers: List<AirPlayReceiver> = emptyList(),
    val filteredReceivers: List<ReceiverListItem> = emptyList(),
    val pagedReceivers: List<ReceiverListItem> = emptyList(),
    val receiverPage: Int = 0,
    val receiverTotalPages: Int = 1,
    val selectedReceiver: AirPlayReceiver? = null,
    val activeTargetName: String = "",
    val manualHost: String = "",
    val manualPort: String = "7000",
    val deviceSearchQuery: String = "",
    val favoriteKeys: Set<String> = emptySet(),
    val deviceAliases: Map<String, String> = emptyMap(),
    val cameras: List<CameraDeviceOption> = emptyList(),
    val options: MirrorOptions = MirrorOptions(),
    val isCameraPreviewEnabled: Boolean = true,
    val isCameraPreviewMirrored: Boolean = false,
    val volumePercent: Int = DEFAULT_VOLUME_PERCENT,
    val isMuted: Boolean = false,
    val isScanning: Boolean = false,
    val mirrorState: MirrorState = MirrorState.IDLE,
    val statusDetail: String = "就绪",
    val stats: StreamStats? = null,
    val credentialPrompt: CredentialPrompt? = null,
    val renamingReceiver: ReceiverListItem? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "MainViewModel"
    }

    private val settingsStore = SettingsStore(application)
    private val discovery = NsdAirPlayDiscovery(application)
    private var scanJob: Job? = null
    private val discoveryLock = Any()
    private var nsdReceivers: List<AirPlayReceiver> = emptyList()
    private var goReceivers: List<AirPlayReceiver> = emptyList()

    private val _uiState = MutableStateFlow(loadInitialState(application))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()
    val logs: StateFlow<List<String>> = GoCoreBridge.logs

    private var pendingTarget: AirPlayReceiver? = null

    init {
        GoCoreBridge.ensureInitialized(application)
        viewModelScope.launch {
            GoCoreBridge.state.collect { st ->
                _uiState.update { state ->
                    val targetName = if (st == MirrorState.IDLE) "" else state.activeTargetName
                    state.copy(mirrorState = st, activeTargetName = targetName)
                }
            }
        }
        viewModelScope.launch {
            GoCoreBridge.statusDetail.collect { detail ->
                _uiState.update { it.copy(statusDetail = detail) }
            }
        }
        viewModelScope.launch {
            GoCoreBridge.stats.collect { stats ->
                _uiState.update { it.copy(stats = stats) }
            }
        }
        viewModelScope.launch {
            GoCoreBridge.credentialPrompt.collect { prompt ->
                _uiState.update { it.copy(credentialPrompt = prompt) }
            }
        }
        startDiscovery()
    }

    private fun loadInitialState(app: Application): MainUiState {
        val persisted = settingsStore.load()
        val cameras = CameraCatalog.listCameras(app)
        val initialCameraId = persisted.options.cameraId
            .takeIf { id -> cameras.any { it.id == id } }
            ?: cameras.firstOrNull()?.id.orEmpty()
        val options = persisted.options.copy(cameraId = initialCameraId)
        return MainUiState(
            cameras = cameras,
            options = options,
            isCameraPreviewEnabled = persisted.isCameraPreviewEnabled,
            isCameraPreviewMirrored = persisted.isCameraPreviewMirrored,
            volumePercent = persisted.volumePercent,
            isMuted = persisted.isMuted,
            favoriteKeys = persisted.favoriteKeys,
            deviceAliases = persisted.deviceAliases,
            manualHost = persisted.manualHost,
            manualPort = persisted.manualPort,
        )
    }

    fun startDiscovery() {
        scanJob?.cancel()
        _uiState.update { it.copy(isScanning = true) }
        scanJob = viewModelScope.launch {
            launch {
                discovery.observeReceivers().collect { list ->
                    synchronized(discoveryLock) {
                        nsdReceivers = list
                    }
                    mergeAndPublishReceivers()
                }
            }
            launch(Dispatchers.IO) {
                runCatching {
                    val goDevices = GoCoreBridge.discoverDevices(getApplication(), 2500)
                    synchronized(discoveryLock) {
                        goReceivers = goDevices
                    }
                    mergeAndPublishReceivers()
                }.onFailure { err ->
                    GoCoreBridge.appendLog("[ANDROID] Go mDNS discovery warning: ${err.message}")
                }
                _uiState.update { it.copy(isScanning = false) }
            }
        }
    }

    private fun mergeAndPublishReceivers() {
        val merged = synchronized(discoveryLock) {
            (nsdReceivers + goReceivers).distinctBy { it.stableKey }
        }
        updateReceivers { merged }
    }

    fun stopDiscovery() {
        scanJob?.cancel()
        scanJob = null
        _uiState.update { it.copy(isScanning = false) }
    }

    fun refreshCameras() {
        val cameras = CameraCatalog.listCameras(getApplication())
        _uiState.update { state ->
            val currentId = state.options.cameraId
            val nextId = currentId.takeIf { id -> cameras.any { it.id == id } }
                ?: cameras.firstOrNull()?.id.orEmpty()
            val nextState = state.copy(
                cameras = cameras,
                options = state.options.copy(cameraId = nextId),
            )
            persist(nextState)
            nextState
        }
        GoCoreBridge.appendLog("[ANDROID] 刷新摄像头列表: 共检测到 ${cameras.size} 个可用摄像头")
    }

    fun selectReceiver(receiver: AirPlayReceiver) {
        _uiState.update { it.copy(selectedReceiver = receiver) }
    }

    fun updateManualHost(host: String) {
        _uiState.update { state ->
            val next = state.copy(manualHost = host)
            persist(next)
            next
        }
    }

    fun updateManualPort(port: String) {
        _uiState.update { state ->
            val next = state.copy(manualPort = port)
            persist(next)
            next
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { state ->
            rebuildFilteredList(state.copy(deviceSearchQuery = query), requestedPage = 0)
        }
    }

    fun previousReceiverPage() {
        goToReceiverPage(_uiState.value.receiverPage - 1)
    }

    fun nextReceiverPage() {
        goToReceiverPage(_uiState.value.receiverPage + 1)
    }

    fun goToReceiverPage(page: Int) {
        _uiState.update { state ->
            val totalPages = maxOf(1, state.receiverTotalPages)
            val clampedPage = page.coerceIn(0, totalPages - 1)
            if (clampedPage == state.receiverPage) {
                return@update state
            }
            val paged = sliceReceiversPage(state.filteredReceivers, clampedPage)
            Log.d(
                TAG,
                "receiver page changed: ${clampedPage + 1}/$totalPages " +
                    "(items=${paged.size}, total=${state.filteredReceivers.size})",
            )
            state.copy(
                pagedReceivers = paged,
                receiverPage = clampedPage,
            )
        }
    }

    fun toggleFavorite(receiver: AirPlayReceiver) {
        _uiState.update { state ->
            val key = receiver.stableKey
            val nextFavs = state.favoriteKeys.toMutableSet().apply {
                if (!add(key)) remove(key)
            }
            val next = rebuildFilteredList(state.copy(favoriteKeys = nextFavs))
            persist(next)
            next
        }
    }

    fun openRenameDialog(item: ReceiverListItem) {
        _uiState.update { it.copy(renamingReceiver = item) }
    }

    fun dismissRenameDialog() {
        _uiState.update { it.copy(renamingReceiver = null) }
    }

    fun confirmRenameDevice(receiver: AirPlayReceiver, newAlias: String) {
        val trimmed = newAlias.trim()
        _uiState.update { state ->
            val nextAliases = state.deviceAliases.toMutableMap().apply {
                if (trimmed.isEmpty()) remove(receiver.stableKey) else put(receiver.stableKey, trimmed)
            }
            val next = rebuildFilteredList(
                state.copy(
                    deviceAliases = nextAliases,
                    renamingReceiver = null,
                )
            )
            persist(next)
            next
        }
    }

    fun updateVideoSourceMode(mode: VideoSourceMode) {
        _uiState.update { state ->
            val adjustedAudio = if (mode == VideoSourceMode.CAMERA && state.options.audioSourceMode == AudioSourceMode.SYSTEM) {
                AudioSourceMode.MICROPHONE
            } else {
                state.options.audioSourceMode
            }
            val camId = if (mode == VideoSourceMode.CAMERA && state.options.cameraId.isBlank()) {
                state.cameras.firstOrNull()?.id.orEmpty()
            } else {
                state.options.cameraId
            }
            val next = state.copy(
                options = state.options.copy(
                    videoSourceMode = mode,
                    audioSourceMode = adjustedAudio,
                    cameraId = camId,
                ),
            )
            persist(next)
            next
        }
    }

    fun updateCameraId(cameraId: String) {
        _uiState.update { state ->
            val next = state.copy(options = state.options.copy(cameraId = cameraId))
            persist(next)
            next
        }
        val state = _uiState.value
        if (state.mirrorState != MirrorState.IDLE &&
            state.mirrorState != MirrorState.ERROR &&
            state.options.videoSourceMode == VideoSourceMode.CAMERA &&
            MirrorForegroundService.isRunning
        ) {
            val app = getApplication<Application>()
            app.startService(MirrorForegroundService.createSwitchCameraIntent(app, cameraId))
        }
    }

    fun switchToNextCamera() {
        val state = _uiState.value
        val cams = state.cameras
        if (cams.size < 2) return
        val currentIdx = cams.indexOfFirst { it.id == state.options.cameraId }.coerceAtLeast(0)
        val nextCam = cams[(currentIdx + 1) % cams.size]
        updateCameraId(nextCam.id)
    }

    fun rotateCameraClockwise() {
        rotateCameraBy(90)
    }

    fun rotateCameraCounterClockwise() {
        rotateCameraBy(270)
    }

    private fun rotateCameraBy(deltaDegrees: Int) {
        var updatedDegrees = 0
        _uiState.update { state ->
            updatedDegrees = ((state.options.cameraRotationDegrees + deltaDegrees) % 360 + 360) % 360
            val next = state.copy(
                options = state.options.copy(cameraRotationDegrees = updatedDegrees),
            )
            persist(next)
            next
        }
        val state = _uiState.value
        if (state.mirrorState != MirrorState.IDLE &&
            state.mirrorState != MirrorState.ERROR &&
            state.options.videoSourceMode == VideoSourceMode.CAMERA &&
            MirrorForegroundService.isRunning
        ) {
            val app = getApplication<Application>()
            app.startService(MirrorForegroundService.createRotateCameraIntent(app, updatedDegrees))
        }
    }

    fun updateAudioSourceMode(mode: AudioSourceMode) {
        _uiState.update { state ->
            val resolved = if (state.options.videoSourceMode == VideoSourceMode.CAMERA && mode == AudioSourceMode.SYSTEM) {
                AudioSourceMode.MICROPHONE
            } else {
                mode
            }
            val next = state.copy(options = state.options.copy(audioSourceMode = resolved))
            persist(next)
            next
        }
    }

    fun toggleCameraPreview() {
        _uiState.update { state ->
            val next = state.copy(isCameraPreviewEnabled = !state.isCameraPreviewEnabled)
            persist(next)
            next
        }
    }

    fun toggleCameraPreviewMirrored() {
        _uiState.update { state ->
            val next = state.copy(isCameraPreviewMirrored = !state.isCameraPreviewMirrored)
            persist(next)
            next
        }
    }

    fun updateOptions(transform: (MirrorOptions) -> MirrorOptions) {
        _uiState.update { state ->
            val next = state.copy(options = transform(state.options))
            persist(next)
            next
        }
    }

    fun resetSettings() {
        _uiState.update { state ->
            val defaultCamId = state.cameras.firstOrNull()?.id.orEmpty()
            val next = state.copy(
                options = MirrorOptions(cameraId = defaultCamId),
                volumePercent = DEFAULT_VOLUME_PERCENT,
                isMuted = false,
            )
            persist(next)
            next
        }
        GoCoreBridge.appendLog("[ANDROID] 已恢复默认投屏设置")
    }

    fun resolveTargetReceiver(): AirPlayReceiver? {
        val state = _uiState.value
        val host = state.manualHost.trim()
        val target = if (host.isNotEmpty()) {
            val port = state.manualPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: 7000
            AirPlayReceiver(name = host, host = host, port = port)
        } else {
            state.selectedReceiver
        }
        pendingTarget = target
        return target
    }

    fun displayNameFor(receiver: AirPlayReceiver): String {
        val alias = _uiState.value.deviceAliases[receiver.stableKey]
        return alias?.takeIf { it.isNotBlank() } ?: receiver.name.ifBlank { receiver.host }
    }

    fun onMediaProjectionResult(resultCode: Int, data: Intent) {
        val target = pendingTarget ?: resolveTargetReceiver() ?: return
        val state = _uiState.value
        val initialDb = if (state.isMuted) MUTE_VOLUME_DB else volumePercentToDb(state.volumePercent)
        _uiState.update { it.copy(activeTargetName = displayNameFor(target)) }
        val intent = MirrorForegroundService.createStartScreenIntent(
            context = getApplication(),
            resultCode = resultCode,
            resultData = data,
            receiver = target,
            options = state.options,
            volumeDb = initialDb,
        )
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    fun startCameraMirroring() {
        val target = pendingTarget ?: resolveTargetReceiver() ?: return
        val state = _uiState.value
        val initialDb = if (state.isMuted) MUTE_VOLUME_DB else volumePercentToDb(state.volumePercent)
        _uiState.update { it.copy(activeTargetName = displayNameFor(target)) }
        val intent = MirrorForegroundService.createStartCameraIntent(
            context = getApplication(),
            receiver = target,
            options = state.options,
            volumeDb = initialDb,
        )
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    fun submitCredential(secret: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { GoCoreBridge.submitCredential(secret) }
                .onFailure { GoCoreBridge.appendLog("[ANDROID] submit credential error: ${it.message}") }
        }
    }

    fun reopenCredentialPrompt() {
        GoCoreBridge.reopenCredentialPrompt()
    }

    fun cancelCredentialPrompt() {
        stopMirroring()
    }

    fun setVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val shouldMute = clamped == 0
        var changed = false
        _uiState.update { state ->
            if (state.volumePercent == clamped && state.isMuted == shouldMute) {
                return@update state
            }
            changed = true
            val next = state.copy(volumePercent = clamped, isMuted = shouldMute)
            persist(next)
            next
        }
        if (changed) {
            applyCurrentVolumeIfStreaming()
        }
    }

    fun mute() {
        _uiState.update { state ->
            val next = state.copy(isMuted = true)
            persist(next)
            next
        }
        applyCurrentVolumeIfStreaming()
    }

    fun unmute() {
        _uiState.update { state ->
            val nextPercent = if (state.volumePercent <= 0) 50 else state.volumePercent
            val next = state.copy(isMuted = false, volumePercent = nextPercent)
            persist(next)
            next
        }
        applyCurrentVolumeIfStreaming()
    }

    private fun applyCurrentVolumeIfStreaming() {
        val state = _uiState.value
        if (state.mirrorState != MirrorState.STREAMING) return
        val db = if (state.isMuted) MUTE_VOLUME_DB else volumePercentToDb(state.volumePercent)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { GoCoreBridge.setVolumeDB(db) }
                .onFailure { GoCoreBridge.appendLog("[ANDROID] volume update failed: ${it.message}") }
        }
    }

    fun clearLogs() {
        GoCoreBridge.clearLogs()
    }

    fun exportLogsText(): String = GoCoreBridge.logs.value.joinToString(separator = "\n")

    fun stopMirroring() {
        val app = getApplication<Application>()
        if (MirrorForegroundService.isRunning) {
            app.startService(MirrorForegroundService.createStopIntent(app))
        }
        viewModelScope.launch(Dispatchers.IO) {
            GoCoreBridge.stop()
        }
    }

    private fun updateReceivers(transform: (List<AirPlayReceiver>) -> List<AirPlayReceiver>) {
        _uiState.update { state ->
            val updated = transform(state.receivers)
            val selected = state.selectedReceiver?.let { cur ->
                updated.firstOrNull { it.stableKey == cur.stableKey } ?: cur
            } ?: updated.firstOrNull()
            rebuildFilteredList(state.copy(receivers = updated, selectedReceiver = selected))
        }
    }

    private fun rebuildFilteredList(
        state: MainUiState,
        requestedPage: Int = state.receiverPage,
    ): MainUiState {
        val query = state.deviceSearchQuery.trim()
        val items = state.receivers.map { dev ->
            val alias = state.deviceAliases[dev.stableKey].orEmpty()
            val displayName = alias.ifBlank { dev.name.ifBlank { dev.host } }
            val isFav = state.favoriteKeys.contains(dev.stableKey)
            val subtitle = buildList {
                if (alias.isNotBlank() && dev.name.isNotBlank()) add(dev.name)
                add("${dev.host}:${dev.port}")
                if (dev.model.isNotBlank()) add(dev.model)
            }.joinToString(" · ")
            ReceiverListItem(
                receiver = dev,
                displayName = displayName,
                alias = alias,
                subtitle = subtitle,
                isFavorite = isFav,
            )
        }.filter { item ->
            if (query.isEmpty()) {
                true
            } else {
                item.displayName.contains(query, ignoreCase = true) ||
                    item.receiver.name.contains(query, ignoreCase = true) ||
                    item.receiver.host.contains(query, ignoreCase = true) ||
                    item.receiver.model.contains(query, ignoreCase = true)
            }
        }.sortedWith(
            compareByDescending<ReceiverListItem> { it.isFavorite }
                .thenBy { it.displayName.lowercase() }
        )
        val totalPages = maxOf(1, (items.size + RECEIVER_PAGE_SIZE - 1) / RECEIVER_PAGE_SIZE)
        val clampedPage = requestedPage.coerceIn(0, totalPages - 1)
        val paged = sliceReceiversPage(items, clampedPage)
        return state.copy(
            filteredReceivers = items,
            pagedReceivers = paged,
            receiverPage = clampedPage,
            receiverTotalPages = totalPages,
        )
    }

    private fun sliceReceiversPage(
        items: List<ReceiverListItem>,
        page: Int,
    ): List<ReceiverListItem> {
        if (items.isEmpty()) return emptyList()
        val fromIndex = page * RECEIVER_PAGE_SIZE
        if (fromIndex >= items.size) return emptyList()
        val toIndex = minOf(fromIndex + RECEIVER_PAGE_SIZE, items.size)
        return items.subList(fromIndex, toIndex).toList()
    }

    private fun persist(state: MainUiState) {
        settingsStore.save(
            PersistedSettings(
                options = state.options,
                volumePercent = state.volumePercent,
                isMuted = state.isMuted,
                isCameraPreviewEnabled = state.isCameraPreviewEnabled,
                isCameraPreviewMirrored = state.isCameraPreviewMirrored,
                favoriteKeys = state.favoriteKeys,
                deviceAliases = state.deviceAliases,
                manualHost = state.manualHost,
                manualPort = state.manualPort,
            )
        )
    }

    override fun onCleared() {
        stopDiscovery()
        super.onCleared()
    }
}

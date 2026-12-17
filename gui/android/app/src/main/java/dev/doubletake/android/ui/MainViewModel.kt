package dev.doubletake.android.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.doubletake.android.bridge.CredentialPrompt
import dev.doubletake.android.bridge.GoCoreBridge
import dev.doubletake.android.discovery.NsdAirPlayDiscovery
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.StreamStats
import dev.doubletake.android.service.MirrorForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val receivers: List<AirPlayReceiver> = emptyList(),
    val selectedReceiver: AirPlayReceiver? = null,
    val manualHost: String = "",
    val manualPort: String = "7000",
    val options: MirrorOptions = MirrorOptions(),
    val volumeDb: Float = -12f,
    val isScanning: Boolean = false,
    val showLogs: Boolean = false,
    val mirrorState: MirrorState = MirrorState.IDLE,
    val statusDetail: String = "Ready",
    val stats: StreamStats? = null,
    val credentialPrompt: CredentialPrompt? = null,
    val logs: List<String> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val discovery = NsdAirPlayDiscovery(application)
    private var scanJob: Job? = null

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var pendingTarget: AirPlayReceiver? = null

    init {
        GoCoreBridge.ensureInitialized(application)
        viewModelScope.launch {
            GoCoreBridge.state.collect { st ->
                _uiState.update { it.copy(mirrorState = st) }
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
        viewModelScope.launch {
            GoCoreBridge.logs.collect { logs ->
                _uiState.update { it.copy(logs = logs) }
            }
        }
        startDiscovery()
    }

    fun startDiscovery() {
        scanJob?.cancel()
        _uiState.update { it.copy(isScanning = true) }
        scanJob = viewModelScope.launch {
            launch {
                discovery.observeReceivers().collect { list ->
                    _uiState.update { state ->
                        val selected = state.selectedReceiver?.let { cur ->
                            list.firstOrNull { it.stableKey == cur.stableKey } ?: cur
                        } ?: list.firstOrNull()
                        state.copy(receivers = list, selectedReceiver = selected)
                    }
                }
            }
            launch(Dispatchers.IO) {
                runCatching {
                    val goDevices = GoCoreBridge.discoverDevices(getApplication(), 2500)
                    if (goDevices.isNotEmpty()) {
                        _uiState.update { state ->
                            val merged = (state.receivers + goDevices).distinctBy { it.stableKey }
                            state.copy(
                                receivers = merged,
                                selectedReceiver = state.selectedReceiver ?: merged.firstOrNull(),
                            )
                        }
                    }
                }
            }
        }
    }

    fun stopDiscovery() {
        scanJob?.cancel()
        scanJob = null
        _uiState.update { it.copy(isScanning = false) }
    }

    fun selectReceiver(receiver: AirPlayReceiver) {
        _uiState.update { it.copy(selectedReceiver = receiver) }
    }

    fun updateManualHost(host: String) {
        _uiState.update { it.copy(manualHost = host) }
    }

    fun updateManualPort(port: String) {
        _uiState.update { it.copy(manualPort = port) }
    }

    fun updateOptions(transform: (MirrorOptions) -> MirrorOptions) {
        _uiState.update { it.copy(options = transform(it.options)) }
    }

    fun toggleLogs() {
        _uiState.update { it.copy(showLogs = !it.showLogs) }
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

    fun onMediaProjectionResult(resultCode: Int, data: Intent) {
        val target = pendingTarget ?: resolveTargetReceiver() ?: return
        val state = _uiState.value
        val intent = MirrorForegroundService.createStartIntent(
            context = getApplication(),
            resultCode = resultCode,
            resultData = data,
            receiver = target,
            options = state.options,
            volumeDb = state.volumeDb.toDouble(),
        )
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    fun submitCredential(secret: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { GoCoreBridge.submitCredential(secret) }
                .onFailure { GoCoreBridge.appendLog("[ANDROID] submit credential error: ${it.message}") }
        }
    }

    fun cancelCredentialPrompt() {
        stopMirroring()
    }

    fun setVolumeDb(db: Float) {
        _uiState.update { it.copy(volumeDb = db) }
        if (_uiState.value.mirrorState == MirrorState.STREAMING) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { GoCoreBridge.setVolumeDB(db.toDouble()) }
            }
        }
    }

    fun stopMirroring() {
        val app = getApplication<Application>()
        if (MirrorForegroundService.isRunning) {
            app.startService(MirrorForegroundService.createStopIntent(app))
        }
        viewModelScope.launch(Dispatchers.IO) {
            GoCoreBridge.stop()
        }
    }

    override fun onCleared() {
        stopDiscovery()
        super.onCleared()
    }
}

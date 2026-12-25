using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using DoubletakeGui.Models;
using DoubletakeGui.Services;

namespace DoubletakeGui.ViewModels;

public sealed class CredentialPromptRequest
{
    public string TargetLabel { get; init; } = string.Empty;
    public string TargetIp { get; init; } = string.Empty;
    public string CredentialKind { get; init; } = "pin";
}

public sealed class MainViewModel : ViewModelBase
{
    private const double MinVolumeDb = -30.0;
    private const double MaxVolumeDb = 0.0;
    private const long PreviewStatsLogIntervalMs = 5000;

    private sealed record PendingPreviewFrame(byte[] Data, int Width, int Height, int Stride, int Generation);

    private readonly AppLogger _logger;
    private readonly SettingsStore _settingsStore;
    private readonly DoubletakeCliService _cli;
    private readonly CameraPreviewService _cameraPreview;
    private readonly DispatcherTimer _pollTimer;
    private readonly DispatcherTimer _logRefreshTimer;
    private readonly SemaphoreSlim _pollSemaphore = new(1, 1);
    private readonly HashSet<string> _promptedPinTargets = new(StringComparer.OrdinalIgnoreCase);
    private readonly List<DeviceInfo> _allDevices = [];
    private readonly HashSet<string> _favoriteNames = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, string> _deviceAliases = new(StringComparer.OrdinalIgnoreCase);

    private string _doubletakePath = string.Empty;
    private bool _isDaemonRunning;
    private string _daemonStateText = "未连接";
    private string _statusBanner = "就绪：请先确认 doubletake.exe 路径并启动守护进程。";
    private bool _isBusy;
    private CaptureDisplay? _selectedDisplay;
    private CaptureCamera? _selectedCamera;
    private AudioInputDevice? _selectedMic;
    private DeviceInfo? _selectedDevice;
    private StreamInfo? _selectedStream;
    private string _manualTargetIp = string.Empty;
    private string _deviceSearchText = string.Empty;
    private bool _isCredentialDialogOpen;
    private int _pollTickCount;
    private string _lastDisplaysSignature = string.Empty;
    private string _lastCamerasSignature = string.Empty;
    private string _lastMicsSignature = string.Empty;
    private string _lastDevicesSignature = string.Empty;
    private string _lastStreamsSignature = string.Empty;
    private string _lastDaemonStateText = string.Empty;
    private bool _isLogExpanded;
    private bool _logTextDirty;
    private string _logText = string.Empty;
    private bool _lastHasLogEntries;
    private int _volumePercent = 80;
    private string _videoSourceMode = "display";
    private string _audioSourceMode = "monitor";
    private string _savedCameraSelector = string.Empty;
    private string _savedMicSelector = string.Empty;
    private string _resolution = "max";
    private int _fps = 30;
    private bool _noAudio;
    private bool _debugLogging;
    private bool _suppressSave;
    private WriteableBitmap? _cameraPreviewFrame;
    private PendingPreviewFrame? _pendingPreviewFrame;
    private int _previewRenderScheduled;
    private volatile bool _canAcceptPreviewFrames;
    private bool _hasActiveCameraStream;
    private int _previewFrameWidth;
    private int _previewFrameHeight;
    private long _previewRenderedFrames;
    private long _previewDroppedFrames;
    private long _previewRenderTotalTicks;
    private long _previewRenderMaxTicks;
    private long _previewStatsWindowStartTicks;
    private bool _isCameraPreviewEnabled = true;
    private bool _isCameraPreviewActive;
    private bool _isCameraPreviewMirrored;
    private string _cameraPreviewStatusText = "等待摄像头就绪";
    private bool _isWindowMinimized;
    private bool _isStartingCameraCast;
    private bool _wasCameraStreaming;
    private string? _previewTargetCameraId;
    private int _previewGeneration;

    public ObservableCollection<CaptureDisplay> Displays { get; } = [];
    public ObservableCollection<CaptureCamera> Cameras { get; } = [];
    public ObservableCollection<AudioInputDevice> Microphones { get; } = [];
    public ObservableCollection<DeviceInfo> Devices { get; } = [];
    public ObservableCollection<StreamInfo> Streams { get; } = [];
    public ObservableCollection<string> LogEntries => _logger.Entries;
    public string LogText => _logText;

    public bool IsLogExpanded
    {
        get => _isLogExpanded;
        set
        {
            if (SetProperty(ref _isLogExpanded, value))
            {
                if (value)
                {
                    if (_logTextDirty)
                    {
                        RebuildLogTextNow();
                    }
                }
                else
                {
                    _logRefreshTimer.Stop();
                }
            }
        }
    }

    public event Func<CredentialPromptRequest, Task<string?>>? CredentialRequested;
    public event Func<DeviceInfo, string?>? RenameDeviceRequested;
    public event Func<string?>? BrowseExeRequested;

    public string DoubletakePath
    {
        get => _doubletakePath;
        set
        {
            if (SetProperty(ref _doubletakePath, value))
            {
                SaveSettings();
                RefreshCommandStates();
            }
        }
    }

    public bool IsDaemonRunning
    {
        get => _isDaemonRunning;
        private set
        {
            if (SetProperty(ref _isDaemonRunning, value))
            {
                OnPropertyChanged(nameof(DaemonToggleLabel));
                RefreshCommandStates();
            }
        }
    }

    public string DaemonToggleLabel => IsDaemonRunning ? "停止 Daemon" : "启动 Daemon";

    public string DaemonStateText
    {
        get => _daemonStateText;
        private set => SetProperty(ref _daemonStateText, value);
    }

    public string StatusBanner
    {
        get => _statusBanner;
        private set => SetProperty(ref _statusBanner, value);
    }

    public bool IsBusy
    {
        get => _isBusy;
        private set
        {
            if (SetProperty(ref _isBusy, value))
            {
                RefreshCommandStates();
            }
        }
    }

    public CaptureDisplay? SelectedDisplay
    {
        get => _selectedDisplay;
        set
        {
            if (SetProperty(ref _selectedDisplay, value))
            {
                SaveSettings();
            }
        }
    }

    public CaptureCamera? SelectedCamera
    {
        get => _selectedCamera;
        set
        {
            if (SetProperty(ref _selectedCamera, value))
            {
                if (value is not null)
                {
                    _savedCameraSelector = value.EffectiveSelector;
                }
                SaveSettings();
                RefreshCommandStates();
                SyncCameraPreviewState();
            }
        }
    }

    public WriteableBitmap? CameraPreviewFrame
    {
        get => _cameraPreviewFrame;
        private set => SetProperty(ref _cameraPreviewFrame, value);
    }

    public bool IsCameraPreviewEnabled
    {
        get => _isCameraPreviewEnabled;
        set
        {
            if (SetProperty(ref _isCameraPreviewEnabled, value))
            {
                OnPropertyChanged(nameof(CameraPreviewToggleLabel));
                SyncCameraPreviewState();
            }
        }
    }

    public bool IsCameraPreviewActive
    {
        get => _isCameraPreviewActive;
        private set
        {
            if (SetProperty(ref _isCameraPreviewActive, value))
            {
                OnPropertyChanged(nameof(ShowCameraPreviewPlaceholder));
            }
        }
    }

    public bool ShowCameraPreviewPlaceholder => !IsCameraPreviewActive;

    public bool IsCameraPreviewMirrored
    {
        get => _isCameraPreviewMirrored;
        set
        {
            if (SetProperty(ref _isCameraPreviewMirrored, value))
            {
                OnPropertyChanged(nameof(CameraPreviewScaleX));
            }
        }
    }

    public double CameraPreviewScaleX => IsCameraPreviewMirrored ? -1.0 : 1.0;

    public string CameraPreviewToggleLabel => IsCameraPreviewEnabled ? "关闭预览" : "开启预览";

    public string CameraPreviewStatusText
    {
        get => _cameraPreviewStatusText;
        private set => SetProperty(ref _cameraPreviewStatusText, value);
    }

    public AudioInputDevice? SelectedMic
    {
        get => _selectedMic;
        set
        {
            if (SetProperty(ref _selectedMic, value))
            {
                if (value is not null)
                {
                    _savedMicSelector = value.EffectiveSelector;
                }
                SaveSettings();
                RefreshCommandStates();
            }
        }
    }

    public bool IsDisplayMode
    {
        get => string.Equals(_videoSourceMode, "display", StringComparison.OrdinalIgnoreCase);
        set
        {
            if (value)
            {
                SetVideoSourceMode("display");
            }
        }
    }

    public bool IsCameraMode
    {
        get => string.Equals(_videoSourceMode, "camera", StringComparison.OrdinalIgnoreCase);
        set
        {
            if (value)
            {
                SetVideoSourceMode("camera");
            }
        }
    }

    public bool HasCameras => Cameras.Count > 0;
    public bool ShowNoCameraHint => IsCameraMode && Cameras.Count == 0;

    public bool IsSystemAudioMode
    {
        get => string.Equals(_audioSourceMode, "monitor", StringComparison.OrdinalIgnoreCase);
        set
        {
            if (value)
            {
                SetAudioSourceMode("monitor");
            }
        }
    }

    public bool IsMicAudioMode
    {
        get => string.Equals(_audioSourceMode, "mic", StringComparison.OrdinalIgnoreCase);
        set
        {
            if (value)
            {
                SetAudioSourceMode("mic");
            }
        }
    }

    public bool IsNoAudioMode
    {
        get => string.Equals(_audioSourceMode, "none", StringComparison.OrdinalIgnoreCase);
        set
        {
            if (value)
            {
                SetAudioSourceMode("none");
            }
        }
    }

    public bool HasMicrophones => Microphones.Count > 0;
    public bool ShowNoMicHint => IsMicAudioMode && Microphones.Count == 0;

    private void SetVideoSourceMode(string mode)
    {
        if (string.Equals(_videoSourceMode, mode, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        _videoSourceMode = mode;
        OnPropertyChanged(nameof(IsDisplayMode));
        OnPropertyChanged(nameof(IsCameraMode));
        OnPropertyChanged(nameof(ShowNoCameraHint));
        SaveSettings();
        RefreshCommandStates();
        SyncCameraPreviewState();
    }

    private void SetAudioSourceMode(string mode)
    {
        if (string.Equals(_audioSourceMode, mode, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        _audioSourceMode = mode;
        _noAudio = string.Equals(mode, "none", StringComparison.OrdinalIgnoreCase);
        OnPropertyChanged(nameof(IsSystemAudioMode));
        OnPropertyChanged(nameof(IsMicAudioMode));
        OnPropertyChanged(nameof(IsNoAudioMode));
        OnPropertyChanged(nameof(NoAudio));
        OnPropertyChanged(nameof(ShowNoMicHint));
        SaveSettings();
        RefreshCommandStates();
    }

    public DeviceInfo? SelectedDevice
    {
        get => _selectedDevice;
        set
        {
            if (SetProperty(ref _selectedDevice, value))
            {
                RefreshCommandStates();
            }
        }
    }

    public StreamInfo? SelectedStream
    {
        get => _selectedStream;
        set
        {
            if (SetProperty(ref _selectedStream, value))
            {
                RefreshCommandStates();
            }
        }
    }

    public string ManualTargetIp
    {
        get => _manualTargetIp;
        set
        {
            if (SetProperty(ref _manualTargetIp, value))
            {
                RefreshCommandStates();
            }
        }
    }

    public string DeviceSearchText
    {
        get => _deviceSearchText;
        set
        {
            if (SetProperty(ref _deviceSearchText, value))
            {
                ApplyDeviceFilterAndSort();
                ClearSearchCommand?.RaiseCanExecuteChanged();
            }
        }
    }

    public int VolumePercent
    {
        get => _volumePercent;
        set
        {
            var clamped = Math.Clamp(value, 0, 100);
            if (SetProperty(ref _volumePercent, clamped))
            {
                OnPropertyChanged(nameof(VolumeLabel));
            }
        }
    }

    public string VolumeLabel => $"{VolumePercent}% ({PercentToDb(VolumePercent):0.0} dB)";

    public string Resolution
    {
        get => _resolution;
        set
        {
            if (SetProperty(ref _resolution, value))
            {
                SaveSettings();
            }
        }
    }

    public int Fps
    {
        get => _fps;
        set
        {
            if (SetProperty(ref _fps, value))
            {
                SaveSettings();
            }
        }
    }

    public bool NoAudio
    {
        get => _noAudio;
        set
        {
            if (SetProperty(ref _noAudio, value))
            {
                SetAudioSourceMode(value ? "none" : "monitor");
            }
        }
    }

    public bool DebugLogging
    {
        get => _debugLogging;
        set
        {
            if (SetProperty(ref _debugLogging, value))
            {
                SaveSettings();
            }
        }
    }

    public AsyncRelayCommand ToggleDaemonCommand { get; }
    public AsyncRelayCommand RefreshDisplaysCommand { get; }
    public AsyncRelayCommand RefreshSourcesCommand { get; }
    public AsyncRelayCommand DiscoverDevicesCommand { get; }
    public AsyncRelayCommand ConnectCommand { get; }
    public AsyncRelayCommand SubmitCredentialManualCommand { get; }
    public AsyncRelayCommand DisconnectSelectedCommand { get; }
    public AsyncRelayCommand DisconnectAllCommand { get; }
    public AsyncRelayCommand MuteCommand { get; }
    public AsyncRelayCommand UnmuteCommand { get; }
    public AsyncRelayCommand ApplyVolumeCommand { get; }
    public RelayCommand<DeviceInfo> ToggleFavoriteCommand { get; }
    public RelayCommand<DeviceInfo> RenameDeviceCommand { get; }
    public RelayCommand ClearSearchCommand { get; }
    public RelayCommand BrowseExeCommand { get; }
    public RelayCommand ClearLogsCommand { get; }
    public RelayCommand CopyLogsCommand { get; }
    public RelayCommand OpenLogFolderCommand { get; }
    public RelayCommand ToggleCameraPreviewCommand { get; }

    public MainViewModel(AppLogger logger, SettingsStore settingsStore, DoubletakeCliService cli)
    {
        _logger = logger;
        _settingsStore = settingsStore;
        _cli = cli;
        _cameraPreview = new CameraPreviewService(_logger);
        _cameraPreview.FrameArrived += OnCameraPreviewFrameArrived;
        _cameraPreview.PreviewFailed += OnCameraPreviewFailed;

        _suppressSave = true;
        try
        {
            var saved = _settingsStore.Load();
            _doubletakePath = _cli.ResolveDefaultExePath(saved.DoubletakeExePath);
            _videoSourceMode = string.Equals(saved.VideoSourceMode, "camera", StringComparison.OrdinalIgnoreCase)
                ? "camera"
                : "display";
            _savedCameraSelector = saved.CameraSelector ?? string.Empty;
            _audioSourceMode = saved.AudioSourceMode switch
            {
                "mic" => "mic",
                "none" => "none",
                "monitor" => "monitor",
                _ => saved.NoAudio ? "none" : "monitor"
            };
            _savedMicSelector = saved.MicSelector ?? string.Empty;
            _resolution = string.IsNullOrWhiteSpace(saved.Resolution) ? "max" : saved.Resolution;
            _fps = saved.Fps > 0 ? saved.Fps : 30;
            _noAudio = string.Equals(_audioSourceMode, "none", StringComparison.OrdinalIgnoreCase);
            _debugLogging = saved.DebugLogging;

            foreach (var fav in saved.FavoriteDeviceNames)
            {
                if (!string.IsNullOrWhiteSpace(fav))
                {
                    _favoriteNames.Add(fav.Trim());
                }
            }
            foreach (var kv in saved.DeviceAliases)
            {
                if (!string.IsNullOrWhiteSpace(kv.Key) && !string.IsNullOrWhiteSpace(kv.Value))
                {
                    _deviceAliases[kv.Key.Trim()] = kv.Value.Trim();
                }
            }

            SeedDefaultDisplays(saved.DisplaySelector);
        }
        finally
        {
            _suppressSave = false;
        }

        ToggleDaemonCommand = new AsyncRelayCommand(ToggleDaemonAsync, _logger, () => !IsBusy && (IsDaemonRunning || IsFileValid));
        RefreshSourcesCommand = new AsyncRelayCommand(RefreshDisplaysAsync, _logger, () => !IsBusy && IsFileValid);
        RefreshDisplaysCommand = RefreshSourcesCommand;
        DiscoverDevicesCommand = new AsyncRelayCommand(DiscoverDevicesAsync, _logger, () => !IsBusy && IsFileValid);
        ConnectCommand = new AsyncRelayCommand(ConnectAsync, _logger, CanConnect);
        SubmitCredentialManualCommand = new AsyncRelayCommand(SubmitCredentialManualAsync, _logger, () => !IsBusy && IsDaemonRunning && HasPendingCredential());
        DisconnectSelectedCommand = new AsyncRelayCommand(DisconnectSelectedAsync, _logger, () => !IsBusy && IsDaemonRunning && SelectedStream is not null);
        DisconnectAllCommand = new AsyncRelayCommand(DisconnectAllAsync, _logger, () => !IsBusy && IsDaemonRunning && Streams.Count > 0);
        MuteCommand = new AsyncRelayCommand(() => SetMuteAsync(true), _logger, () => !IsBusy && IsDaemonRunning && Streams.Count > 0);
        UnmuteCommand = new AsyncRelayCommand(() => SetMuteAsync(false), _logger, () => !IsBusy && IsDaemonRunning && Streams.Count > 0);
        ApplyVolumeCommand = new AsyncRelayCommand(ApplyVolumeAsync, _logger, () => !IsBusy && IsDaemonRunning && !string.IsNullOrWhiteSpace(ResolveVolumeTarget()));

        ToggleFavoriteCommand = new RelayCommand<DeviceInfo>(ToggleFavorite);
        RenameDeviceCommand = new RelayCommand<DeviceInfo>(RenameDevice);
        ClearSearchCommand = new RelayCommand(() => DeviceSearchText = string.Empty, () => !string.IsNullOrWhiteSpace(DeviceSearchText));
        BrowseExeCommand = new RelayCommand(BrowseExe);
        ClearLogsCommand = new RelayCommand(() => _logger.ClearUiEntries());
        CopyLogsCommand = new RelayCommand(CopyLogs, () => _logger.Entries.Count > 0);
        OpenLogFolderCommand = new RelayCommand(OpenLogFolder);
        ToggleCameraPreviewCommand = new RelayCommand(() => IsCameraPreviewEnabled = !IsCameraPreviewEnabled);

        _logRefreshTimer = new DispatcherTimer(DispatcherPriority.Background)
        {
            Interval = TimeSpan.FromMilliseconds(200)
        };
        _logRefreshTimer.Tick += (_, _) =>
        {
            _logRefreshTimer.Stop();
            if (_isLogExpanded && _logTextDirty)
            {
                RebuildLogTextNow();
            }
        };

        _logTextDirty = _logger.Entries.Count > 0;
        _lastHasLogEntries = _logTextDirty;
        _logger.Entries.CollectionChanged += (_, _) =>
        {
            var hasEntries = _logger.Entries.Count > 0;
            if (hasEntries != _lastHasLogEntries)
            {
                _lastHasLogEntries = hasEntries;
                CopyLogsCommand.RaiseCanExecuteChanged();
            }

            _logTextDirty = true;
            if (_isLogExpanded && !_logRefreshTimer.IsEnabled)
            {
                _logRefreshTimer.Start();
            }
        };

        _pollTimer = new DispatcherTimer
        {
            Interval = TimeSpan.FromSeconds(2)
        };
        _pollTimer.Tick += async (_, _) => await PollStatusSafeAsync();
    }

    private bool IsFileValid => !string.IsNullOrWhiteSpace(DoubletakePath) && File.Exists(DoubletakePath);

    public async Task InitializeAsync()
    {
        _logger.Info($"GUI 初始化开始: exe={DoubletakePath}, favorites={_favoriteNames.Count}, aliases={_deviceAliases.Count}");
        _pollTimer.Start();

        if (!IsFileValid)
        {
            StatusBanner = "未找到 doubletake.exe，请点击“浏览”选择可执行文件。";
            return;
        }

        await EnsureDaemonAndLoadInitialDataAsync();
    }

    public void PrepareForExit()
    {
        _pollTimer.Stop();
        _logRefreshTimer.Stop();
        _logger.Info("GUI 正在退出并清理后台资源...");
        _isWindowMinimized = true;
        _canAcceptPreviewFrames = false;
        Interlocked.Increment(ref _previewGeneration);
        _previewTargetCameraId = null;
        ClearPendingPreviewFrame();
        _previewFrameWidth = 0;
        _previewFrameHeight = 0;
        IsCameraPreviewActive = false;
        CameraPreviewFrame = null;
        CameraPreviewStatusText = "正在退出...";
    }

    public async Task CleanupBackgroundResourcesAsync()
    {
        await _cameraPreview.StopAsync().ConfigureAwait(false);
        _cameraPreview.Dispose();
        await _cli.StopOwnedDaemonAsync(DoubletakePath).ConfigureAwait(false);
    }

    public async Task CleanupAsync()
    {
        PrepareForExit();
        await CleanupBackgroundResourcesAsync().ConfigureAwait(false);
    }

    public void SetWindowMinimized(bool minimized)
    {
        if (_isWindowMinimized == minimized)
        {
            return;
        }
        _isWindowMinimized = minimized;
        SyncCameraPreviewState();
    }

    private async Task EnsureDaemonAndLoadInitialDataAsync()
    {
        IsBusy = true;
        try
        {
            StatusBanner = "正在连接 doubletake daemon...";
            var daemonResult = await _cli.EnsureDaemonRunningAsync(
                DoubletakePath,
                SelectedDisplay?.EffectiveSelector,
                Resolution,
                Fps,
                noAudio: false,
                DebugLogging);

            if (!daemonResult.Success)
            {
                IsDaemonRunning = false;
                DaemonStateText = "未启动";
                StatusBanner = $"Daemon 启动失败：{daemonResult.ErrorMessage}";
                return;
            }

            IsDaemonRunning = true;
            ApplyStatusResponse(daemonResult.Data);
            await RefreshSourcesInternalAsync();
            await DiscoverDevicesInternalAsync();
            StatusBanner = $"Daemon 已就绪（状态：{DaemonStateText}）。";
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task ToggleDaemonAsync()
    {
        if (IsDaemonRunning)
        {
            IsBusy = true;
            try
            {
                StatusBanner = "正在停止 Daemon...";
                var stopResult = await _cli.StopDaemonAsync(DoubletakePath);
                if (!stopResult.Success)
                {
                    _logger.Warn($"停止 Daemon 失败: {stopResult.ErrorMessage}");
                    StatusBanner = $"停止 Daemon 失败：{stopResult.ErrorMessage}";
                    return;
                }

                IsDaemonRunning = false;
                DaemonStateText = "已停止";
                _lastDaemonStateText = "已停止";
                Streams.Clear();
                _lastStreamsSignature = string.Empty;
                _hasActiveCameraStream = false;
                _wasCameraStreaming = false;
                SyncCameraPreviewState();
                StatusBanner = "Daemon 已停止。";
            }
            finally
            {
                IsBusy = false;
            }
            return;
        }

        await EnsureDaemonAndLoadInitialDataAsync();
    }

    private async Task RefreshDisplaysAsync()
    {
        IsBusy = true;
        try
        {
            if (!await EnsureDaemonReadyAsync())
            {
                return;
            }
            await RefreshSourcesInternalAsync();
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task RefreshSourcesInternalAsync()
    {
        var displaysTask = _cli.GetDisplaysAsync(DoubletakePath);
        var camerasTask = _cli.GetCamerasAsync(DoubletakePath);
        var micsTask = _cli.GetMicsAsync(DoubletakePath);
        await Task.WhenAll(displaysTask, camerasTask, micsTask);

        var displaysRes = await displaysTask;
        var camerasRes = await camerasTask;
        var micsRes = await micsTask;

        if (displaysRes.Success && displaysRes.Data is not null)
        {
            var prevSelector = SelectedDisplay?.EffectiveSelector ?? string.Empty;
            ApplyDisplaysList(displaysRes.Data.Displays, prevSelector);
            _lastDisplaysSignature = BuildDisplaysSignature(displaysRes.Data.Displays);
        }
        else
        {
            _logger.Warn($"刷新屏幕失败: {displaysRes.ErrorMessage}");
        }

        if (camerasRes.Success && camerasRes.Data is not null)
        {
            var prevCam = SelectedCamera?.EffectiveSelector ?? _savedCameraSelector;
            ApplyCamerasList(camerasRes.Data.Cameras, prevCam);
            _lastCamerasSignature = BuildCamerasSignature(camerasRes.Data.Cameras);
        }
        else
        {
            _logger.Warn($"刷新摄像头失败: {camerasRes.ErrorMessage}");
        }

        if (micsRes.Success && micsRes.Data is not null)
        {
            var prevMic = SelectedMic?.EffectiveSelector ?? _savedMicSelector;
            ApplyMicsList(micsRes.Data.Microphones, prevMic);
            _lastMicsSignature = BuildMicsSignature(micsRes.Data.Microphones);
        }
        else
        {
            _logger.Warn($"刷新麦克风失败: {micsRes.ErrorMessage}");
        }

        var dCount = displaysRes.Data?.Displays.Count ?? 0;
        var cCount = camerasRes.Data?.Cameras.Count ?? 0;
        var mCount = micsRes.Data?.Microphones.Count ?? 0;
        StatusBanner = $"已识别 {dCount} 块屏幕、{cCount} 个摄像头、{mCount} 个麦克风。";
    }

    private void ApplyDisplaysList(IReadOnlyList<CaptureDisplay> displays, string prevSelector)
    {
        _suppressSave = true;
        try
        {
            Displays.Clear();
            Displays.Add(new CaptureDisplay { SelectorValue = string.Empty, CustomLabel = "默认（Daemon 配置 / 主屏）" });
            Displays.Add(new CaptureDisplay { SelectorValue = "primary", CustomLabel = "主显示器 (primary)" });
            Displays.Add(new CaptureDisplay { SelectorValue = "secondary", CustomLabel = "第一块副屏 (secondary)" });

            foreach (var display in displays)
            {
                Displays.Add(display);
            }

            SelectedDisplay = Displays.FirstOrDefault(d =>
                string.Equals(d.EffectiveSelector, prevSelector, StringComparison.OrdinalIgnoreCase))
                ?? Displays.FirstOrDefault();
        }
        finally
        {
            _suppressSave = false;
        }
    }

    private void ApplyCamerasList(IReadOnlyList<CaptureCamera> cameras, string prevSelector)
    {
        _suppressSave = true;
        try
        {
            Cameras.Clear();
            foreach (var cam in cameras)
            {
                Cameras.Add(cam);
            }

            SelectedCamera = Cameras.FirstOrDefault(c =>
                string.Equals(c.EffectiveSelector, prevSelector, StringComparison.OrdinalIgnoreCase))
                ?? Cameras.FirstOrDefault();

            OnPropertyChanged(nameof(HasCameras));
            OnPropertyChanged(nameof(ShowNoCameraHint));
        }
        finally
        {
            _suppressSave = false;
        }
        SyncCameraPreviewState();
    }

    private void ApplyMicsList(IReadOnlyList<AudioInputDevice> mics, string prevSelector)
    {
        _suppressSave = true;
        try
        {
            Microphones.Clear();
            foreach (var mic in mics)
            {
                Microphones.Add(mic);
            }

            SelectedMic = Microphones.FirstOrDefault(m =>
                string.Equals(m.EffectiveSelector, prevSelector, StringComparison.OrdinalIgnoreCase))
                ?? Microphones.FirstOrDefault(m => m.Default)
                ?? Microphones.FirstOrDefault();

            OnPropertyChanged(nameof(HasMicrophones));
            OnPropertyChanged(nameof(ShowNoMicHint));
        }
        finally
        {
            _suppressSave = false;
        }
    }

    private static string BuildDisplaysSignature(IEnumerable<CaptureDisplay> displays)
        => string.Join(";", displays.Select(d =>
            $"{d.Index}|{d.Id}|{d.Name}|{d.Primary}|{d.Width}x{d.Height}@{d.X},{d.Y}"));

    private static string BuildCamerasSignature(IEnumerable<CaptureCamera> cameras)
        => string.Join(";", cameras.Select(c => $"{c.Index}|{c.Id}|{c.Name}"));

    private static string BuildMicsSignature(IEnumerable<AudioInputDevice> mics)
        => string.Join(";", mics.Select(m => $"{m.Index}|{m.Id}|{m.Name}|{m.Default}"));

    private static string BuildDevicesSignature(IEnumerable<DeviceInfo> devices)
        => string.Join(";", devices
            .OrderBy(d => d.Ip, StringComparer.OrdinalIgnoreCase)
            .ThenBy(d => d.Port)
            .Select(d => $"{d.Ip}:{d.Port}|{d.Name}|{d.Model}|{d.DeviceId}|{d.AudioOnly}"));

    private async Task DiscoverDevicesAsync()
    {
        IsBusy = true;
        try
        {
            if (!await EnsureDaemonReadyAsync())
            {
                return;
            }
            await DiscoverDevicesInternalAsync();
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task DiscoverDevicesInternalAsync()
    {
        StatusBanner = "正在扫描局域网 AirPlay 设备...";
        var result = await _cli.DiscoverAsync(DoubletakePath);
        if (!result.Success || result.Data is null)
        {
            StatusBanner = $"设备扫描失败：{result.ErrorMessage}";
            return;
        }

        _allDevices.Clear();
        _allDevices.AddRange(result.Data.Devices);
        _lastDevicesSignature = BuildDevicesSignature(_allDevices);
        ApplyDeviceFilterAndSort();

        StatusBanner = $"扫描完成，共发现 {_allDevices.Count} 台 AirPlay 设备。";
    }

    private void ApplyDeviceFilterAndSort()
    {
        var prevIp = SelectedDevice?.Ip;
        var keyword = DeviceSearchText.Trim();

        foreach (var device in _allDevices)
        {
            device.IsFavorite = !string.IsNullOrWhiteSpace(device.Name) && _favoriteNames.Contains(device.Name);
            device.CustomAlias = !string.IsNullOrWhiteSpace(device.Name) && _deviceAliases.TryGetValue(device.Name, out var alias)
                ? alias
                : null;
        }

        var filtered = _allDevices
            .Where(d => string.IsNullOrEmpty(keyword)
                || d.DisplayName.Contains(keyword, StringComparison.OrdinalIgnoreCase)
                || d.Name.Contains(keyword, StringComparison.OrdinalIgnoreCase)
                || d.Model.Contains(keyword, StringComparison.OrdinalIgnoreCase)
                || d.Ip.Contains(keyword, StringComparison.OrdinalIgnoreCase))
            .OrderByDescending(d => d.IsFavorite)
            .ThenBy(d => d.DisplayName, StringComparer.OrdinalIgnoreCase)
            .ToList();

        Devices.Clear();
        foreach (var dev in filtered)
        {
            Devices.Add(dev);
        }

        if (!string.IsNullOrWhiteSpace(prevIp))
        {
            SelectedDevice = Devices.FirstOrDefault(d => string.Equals(d.Ip, prevIp, StringComparison.OrdinalIgnoreCase));
        }
        if (SelectedDevice is null && Devices.Count > 0)
        {
            SelectedDevice = Devices[0];
        }
    }

    private void ToggleFavorite(DeviceInfo? device)
    {
        if (device is null || string.IsNullOrWhiteSpace(device.Name))
        {
            return;
        }

        if (_favoriteNames.Contains(device.Name))
        {
            _favoriteNames.Remove(device.Name);
            _logger.Info($"取消收藏设备: name={device.Name}");
            StatusBanner = $"已取消收藏“{device.DisplayName}”。";
        }
        else
        {
            _favoriteNames.Add(device.Name);
            _logger.Info($"收藏设备: name={device.Name}");
            StatusBanner = $"已收藏“{device.DisplayName}”，将在列表顶部优先显示。";
        }

        SaveSettings();
        ApplyDeviceFilterAndSort();
    }

    private void RenameDevice(DeviceInfo? device)
    {
        if (device is null || string.IsNullOrWhiteSpace(device.Name) || RenameDeviceRequested is null)
        {
            return;
        }

        var result = RenameDeviceRequested.Invoke(device);
        if (result is null)
        {
            return;
        }

        var trimmed = result.Trim();
        if (string.IsNullOrEmpty(trimmed) || string.Equals(trimmed, device.Name, StringComparison.Ordinal))
        {
            _deviceAliases.Remove(device.Name);
            _logger.Info($"清除设备别名: name={device.Name}");
            StatusBanner = $"已恢复设备原名“{device.Name}”。";
        }
        else
        {
            _deviceAliases[device.Name] = trimmed;
            _logger.Info($"重命名设备: name={device.Name}, alias={trimmed}");
            StatusBanner = $"已将“{device.Name}”重命名为“{trimmed}”。";
        }

        SaveSettings();
        ApplyDeviceFilterAndSort();
        SyncStreamAliases();
    }

    private bool CanConnect(object? _)
    {
        if (IsBusy || !IsFileValid)
        {
            return false;
        }
        return !string.IsNullOrWhiteSpace(ManualTargetIp) || SelectedDevice is not null;
    }

    private async Task ConnectAsync(object? _)
    {
        var manual = ManualTargetIp.Trim();
        var target = !string.IsNullOrWhiteSpace(manual) ? manual : SelectedDevice?.Ip ?? string.Empty;
        var deviceId = string.IsNullOrWhiteSpace(manual) ? SelectedDevice?.DeviceId : null;
        var targetDevice = string.IsNullOrWhiteSpace(manual) ? SelectedDevice : null;

        if (string.IsNullOrWhiteSpace(target))
        {
            StatusBanner = "请先选择一台 AirPlay 设备或输入目标 IP。";
            return;
        }

        string? displaySelector = null;
        string? cameraSelector = null;
        if (IsCameraMode)
        {
            if (SelectedCamera is null)
            {
                StatusBanner = "未检测到可用摄像头，请接入摄像头后点击「刷新采集源」。";
                return;
            }
            if (targetDevice?.AudioOnly == true)
            {
                StatusBanner = "纯音频接收端不支持摄像头投屏，请切换回屏幕投屏或选择视频设备。";
                return;
            }
            cameraSelector = SelectedCamera.EffectiveSelector;
        }
        else
        {
            displaySelector = SelectedDisplay?.EffectiveSelector;
        }

        string? audioSource = null;
        string? micSelector = null;
        bool noAudio = IsNoAudioMode;
        if (IsMicAudioMode)
        {
            if (SelectedMic is null)
            {
                StatusBanner = "未检测到可用麦克风，请接入麦克风后点击「刷新采集源」。";
                return;
            }
            audioSource = "mic";
            micSelector = SelectedMic.EffectiveSelector;
        }
        else if (IsSystemAudioMode)
        {
            audioSource = "monitor";
        }

        IsBusy = true;
        var cameraCastRequested = IsCameraMode;
        var connectSucceeded = false;
        try
        {
            if (cameraCastRequested)
            {
                // 投屏绝对优先：先彻底释放本地预览，确保不与 doubletake.exe 争抢摄像头
                _isStartingCameraCast = true;
                await StopCameraPreviewImmediateAsync("投屏中，已暂停本地预览（优先保障投屏）");
            }

            if (!await EnsureDaemonReadyAsync())
            {
                return;
            }

            _promptedPinTargets.Remove(target);
            var videoDesc = IsCameraMode
                ? $"摄像头:{SelectedCamera?.Name ?? cameraSelector}"
                : $"屏幕:{(string.IsNullOrWhiteSpace(displaySelector) ? "默认" : displaySelector)}";
            var audioDesc = noAudio
                ? "无音频"
                : IsMicAudioMode ? $"麦克风:{SelectedMic?.Name ?? micSelector}" : "系统声音";

            _logger.Info($"发起投屏连接: target={target}, video={videoDesc}, audio={audioDesc}");
            StatusBanner = $"正在连接 {target}（{videoDesc} / {audioDesc}）...";

            var result = await _cli.ConnectAsync(
                DoubletakePath,
                target,
                displaySelector,
                deviceId,
                null,
                cameraSelector,
                audioSource,
                micSelector,
                noAudio);

            if (!result.Success)
            {
                StatusBanner = $"连接失败：{result.ErrorMessage}";
                return;
            }

            connectSucceeded = true;
            if (cameraCastRequested)
            {
                _wasCameraStreaming = true;
            }

            if (result.Data is not null)
            {
                ApplyStatusResponse(result.Data);
                StatusBanner = $"已向 {target} 发起投屏连接（{videoDesc} / {audioDesc}）。";
                await CheckAndPromptCredentialAsync(result.Data);
            }
        }
        finally
        {
            _isStartingCameraCast = false;
            IsBusy = false;
            if (cameraCastRequested && !connectSucceeded && !HasActiveCameraStream())
            {
                SyncCameraPreviewState();
            }
        }
    }

    private async Task SubmitCredentialManualAsync()
    {
        var statusResult = await _cli.GetStatusAsync(DoubletakePath);
        if (!statusResult.Success || statusResult.Data is null)
        {
            StatusBanner = $"查询认证状态失败：{statusResult.ErrorMessage}";
            return;
        }

        _promptedPinTargets.Clear();
        await CheckAndPromptCredentialAsync(statusResult.Data);
    }

    private bool HasPendingCredential()
        => string.Equals(DaemonStateText, "等待认证", StringComparison.Ordinal)
           || Streams.Any(s => string.Equals(s.State, "pin_required", StringComparison.OrdinalIgnoreCase));

    private async Task DisconnectSelectedAsync()
    {
        if (SelectedStream is null)
        {
            return;
        }

        IsBusy = true;
        try
        {
            var target = SelectedStream.DeviceIp;
            StatusBanner = $"正在断开 {SelectedStream.DisplayDeviceName} ({target})...";
            var result = await _cli.DisconnectAsync(DoubletakePath, target);
            StatusBanner = result.Success ? $"已断开 {target}。" : $"断开失败：{result.ErrorMessage}";
            if (result.Data is not null)
            {
                ApplyStatusResponse(result.Data);
            }
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task DisconnectAllAsync()
    {
        IsBusy = true;
        try
        {
            StatusBanner = "正在断开全部投屏会话...";
            var result = await _cli.DisconnectAsync(DoubletakePath, null);
            StatusBanner = result.Success ? "已断开全部投屏会话。" : $"断开失败：{result.ErrorMessage}";
            if (result.Data is not null)
            {
                ApplyStatusResponse(result.Data);
            }
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task SetMuteAsync(bool mute)
    {
        var target = SelectedStream?.DeviceIp;
        IsBusy = true;
        try
        {
            var result = mute
                ? await _cli.MuteAsync(DoubletakePath, target)
                : await _cli.UnmuteAsync(DoubletakePath, target);

            StatusBanner = result.Success
                ? (mute ? "已发送静音命令。" : "已发送取消静音命令。")
                : $"音频控制失败：{result.ErrorMessage}";

            if (result.Data is not null)
            {
                ApplyStatusResponse(result.Data);
            }
        }
        finally
        {
            IsBusy = false;
        }
    }

    private async Task ApplyVolumeAsync()
    {
        var target = ResolveVolumeTarget();
        if (string.IsNullOrWhiteSpace(target))
        {
            StatusBanner = "请先选择要调整音量的活动会话。";
            return;
        }

        var db = PercentToDb(VolumePercent);
        IsBusy = true;
        try
        {
            _logger.Info($"设置设备音量: target={target}, percent={VolumePercent}%, db={db:0.0}");
            var result = await _cli.SetVolumeAsync(DoubletakePath, target, db);
            StatusBanner = result.Success
                ? $"已设置 {target} 音量为 {VolumePercent}% ({db:0.0} dB)。"
                : $"音量调节失败：{result.ErrorMessage}";
        }
        finally
        {
            IsBusy = false;
        }
    }

    private static double PercentToDb(int percent)
        => Math.Round(MinVolumeDb + (Math.Clamp(percent, 0, 100) / 100.0) * (MaxVolumeDb - MinVolumeDb), 1);

    private static int DbToPercent(double db)
        => (int)Math.Round(Math.Clamp((db - MinVolumeDb) / (MaxVolumeDb - MinVolumeDb), 0.0, 1.0) * 100.0);

    private string? ResolveVolumeTarget()
        => SelectedStream?.DeviceIp ?? Streams.FirstOrDefault()?.DeviceIp;

    private async Task<bool> EnsureDaemonReadyAsync()
    {
        if (!IsFileValid)
        {
            StatusBanner = "doubletake.exe 路径无效，请先选择。";
            return false;
        }

        if (IsDaemonRunning)
        {
            return true;
        }

        var res = await _cli.EnsureDaemonRunningAsync(
            DoubletakePath,
            SelectedDisplay?.EffectiveSelector,
            Resolution,
            Fps,
            noAudio: false,
            DebugLogging);

        IsDaemonRunning = res.Success && res.Data is { Ok: true };
        if (!IsDaemonRunning)
        {
            StatusBanner = $"Daemon 未就绪：{res.ErrorMessage}";
        }
        return IsDaemonRunning;
    }

    private async Task PollStatusSafeAsync()
    {
        if (!IsFileValid || !await _pollSemaphore.WaitAsync(0))
        {
            return;
        }

        try
        {
            var result = await _cli.GetStatusAsync(DoubletakePath);
            if (!result.Success || result.Data is null)
            {
                if (IsDaemonRunning)
                {
                    _logger.Warn($"轮询 status 失败，Daemon 可能已退出: {result.ErrorMessage}");
                }
                IsDaemonRunning = false;
                DaemonStateText = "未连接";
                _lastDaemonStateText = "未连接";
                Streams.Clear();
                _lastStreamsSignature = string.Empty;
                _hasActiveCameraStream = false;
                _wasCameraStreaming = false;
                SyncCameraPreviewState();
                return;
            }

            IsDaemonRunning = true;
            ApplyStatusResponse(result.Data);
            await CheckAndPromptCredentialAsync(result.Data);

            if (!IsBusy && !_isWindowMinimized)
            {
                _pollTickCount++;
                // 降低后台子进程轮询频率，避免周期性枚举采集源造成预览卡顿
                if (_pollTickCount % 3 == 0)
                {
                    await RefreshDevicesSilentAsync();
                }
                if (_pollTickCount % 10 == 0)
                {
                    if (IsCameraPreviewActive)
                    {
                        await Task.WhenAll(
                            RefreshDisplaysSilentAsync(),
                            RefreshMicsSilentAsync());
                    }
                    else
                    {
                        await Task.WhenAll(
                            RefreshDisplaysSilentAsync(),
                            RefreshCamerasSilentAsync(),
                            RefreshMicsSilentAsync());
                    }
                }
            }
        }
        catch (Exception ex)
        {
            _logger.Error("状态轮询发生异常", ex);
        }
        finally
        {
            _pollSemaphore.Release();
        }
    }

    public async Task OnSystemDisplaySettingsChangedAsync()
    {
        if (!IsDaemonRunning || IsBusy || !IsFileValid || !await _pollSemaphore.WaitAsync(0))
        {
            return;
        }

        try
        {
            _logger.Info("检测到系统显示配置变化，触发屏幕列表自动刷新...");
            await RefreshDisplaysSilentAsync();
        }
        catch (Exception ex)
        {
            _logger.Error("系统显示配置变化自动刷新失败", ex);
        }
        finally
        {
            _pollSemaphore.Release();
        }
    }

    private async Task RefreshDevicesSilentAsync()
    {
        var result = await _cli.GetDevicesAsync(DoubletakePath);
        if (!result.Success || result.Data is null)
        {
            return;
        }

        var signature = BuildDevicesSignature(result.Data.Devices);
        if (string.Equals(signature, _lastDevicesSignature, StringComparison.Ordinal))
        {
            return;
        }

        _lastDevicesSignature = signature;
        _allDevices.Clear();
        _allDevices.AddRange(result.Data.Devices);
        ApplyDeviceFilterAndSort();
        _logger.Info($"自动刷新 AirPlay 设备列表: count={_allDevices.Count}");
    }

    private async Task RefreshDisplaysSilentAsync()
    {
        var result = await _cli.GetDisplaysAsync(DoubletakePath, logSuccess: false);
        if (!result.Success || result.Data is null)
        {
            return;
        }

        var signature = BuildDisplaysSignature(result.Data.Displays);
        if (string.Equals(signature, _lastDisplaysSignature, StringComparison.Ordinal))
        {
            return;
        }

        _lastDisplaysSignature = signature;
        var prevSelector = SelectedDisplay?.EffectiveSelector ?? string.Empty;
        ApplyDisplaysList(result.Data.Displays, prevSelector);
        _logger.Info($"自动刷新活动显示器列表: count={result.Data.Displays.Count}");
    }

    private async Task RefreshCamerasSilentAsync()
    {
        var result = await _cli.GetCamerasAsync(DoubletakePath, logSuccess: false);
        if (!result.Success || result.Data is null)
        {
            return;
        }

        var signature = BuildCamerasSignature(result.Data.Cameras);
        if (string.Equals(signature, _lastCamerasSignature, StringComparison.Ordinal))
        {
            return;
        }

        _lastCamerasSignature = signature;
        var prevSelector = SelectedCamera?.EffectiveSelector ?? _savedCameraSelector;
        ApplyCamerasList(result.Data.Cameras, prevSelector);
        _logger.Info($"自动刷新摄像头列表: count={result.Data.Cameras.Count}");
    }

    private async Task RefreshMicsSilentAsync()
    {
        var result = await _cli.GetMicsAsync(DoubletakePath, logSuccess: false);
        if (!result.Success || result.Data is null)
        {
            return;
        }

        var signature = BuildMicsSignature(result.Data.Microphones);
        if (string.Equals(signature, _lastMicsSignature, StringComparison.Ordinal))
        {
            return;
        }

        _lastMicsSignature = signature;
        var prevSelector = SelectedMic?.EffectiveSelector ?? _savedMicSelector;
        ApplyMicsList(result.Data.Microphones, prevSelector);
        _logger.Info($"自动刷新麦克风列表: count={result.Data.Microphones.Count}");
    }

    private void ApplyStatusResponse(DaemonResponse? resp)
    {
        if (resp is null)
        {
            return;
        }

        var nextDaemonStateText = resp.State switch
        {
            "idle" => "空闲",
            "discovering" => "扫描中",
            "connecting" => "连接中",
            "streaming" => "投屏中",
            "pin_required" => "等待认证",
            _ => string.IsNullOrWhiteSpace(resp.State) ? "未知" : resp.State
        };
        var stateChanged = !string.Equals(nextDaemonStateText, _lastDaemonStateText, StringComparison.Ordinal);
        if (stateChanged)
        {
            _lastDaemonStateText = nextDaemonStateText;
            DaemonStateText = nextDaemonStateText;
        }

        foreach (var stream in resp.Streams)
        {
            stream.CustomAlias = !string.IsNullOrWhiteSpace(stream.Device) && _deviceAliases.TryGetValue(stream.Device, out var alias)
                ? alias
                : null;
        }

        var streamsSignature = BuildStreamsSignature(resp.Streams);
        var streamsChanged = !string.Equals(streamsSignature, _lastStreamsSignature, StringComparison.Ordinal);
        if (streamsChanged)
        {
            _lastStreamsSignature = streamsSignature;
            var prevSelectedIp = SelectedStream?.DeviceIp;
            Streams.Clear();
            foreach (var stream in resp.Streams)
            {
                Streams.Add(stream);
            }

            if (!string.IsNullOrWhiteSpace(prevSelectedIp))
            {
                SelectedStream = Streams.FirstOrDefault(s =>
                    string.Equals(s.DeviceIp, prevSelectedIp, StringComparison.OrdinalIgnoreCase));
            }
            if (SelectedStream is null && Streams.Count > 0)
            {
                SelectedStream = Streams[0];
            }

            _hasActiveCameraStream = Streams.Any(s => !string.IsNullOrWhiteSpace(s.Camera));
        }

        if (resp.VolumeDb.HasValue)
        {
            VolumePercent = DbToPercent(resp.VolumeDb.Value);
        }

        if (stateChanged || streamsChanged)
        {
            RefreshCommandStates();
        }

        var nowCameraStreaming = _hasActiveCameraStream;
        var pendingConnect = string.Equals(resp.State, "connecting", StringComparison.OrdinalIgnoreCase)
            || string.Equals(resp.State, "pin_required", StringComparison.OrdinalIgnoreCase);

        if (nowCameraStreaming)
        {
            _wasCameraStreaming = true;
            SyncCameraPreviewState();
        }
        else if (_wasCameraStreaming && !pendingConnect)
        {
            _wasCameraStreaming = false;
            // 摄像头投屏停止后延迟 500ms 再恢复预览，留出 daemon 释放设备的时间
            SyncCameraPreviewState(delayMs: 500);
        }
        else
        {
            UpdateCanAcceptPreviewFrames();
        }
    }

    private static string BuildStreamsSignature(IEnumerable<StreamInfo> streams)
        => string.Join(";", streams.Select(s =>
            $"{s.Device}|{s.CustomAlias}|{s.DeviceIp}|{s.State}|{s.Display}|{s.Camera}|{s.MediaSource}|" +
            $"{s.AudioSource}|{s.Mic}|{s.NoAudio}|{s.AudioOnly}|{s.HasAudio}|{s.AudioMuted}|" +
            $"{s.Width}x{s.Height}@{s.Fps}|{s.Codec}|{s.Encoder}|{s.BitrateKbps}|{s.AudioLeadMs}|{s.VideoLeadMs}"));

    private bool HasActiveCameraStream() => _hasActiveCameraStream;

    private bool ShouldRunCameraPreview()
    {
        var shouldRun = IsCameraMode
            && IsCameraPreviewEnabled
            && SelectedCamera is not null
            && !_isWindowMinimized
            && !_isStartingCameraCast
            && !_wasCameraStreaming
            && !_hasActiveCameraStream;
        _canAcceptPreviewFrames = shouldRun;
        return shouldRun;
    }

    private void UpdateCanAcceptPreviewFrames() => _ = ShouldRunCameraPreview();

    private void SyncCameraPreviewState(int delayMs = 0)
    {
        if (!ShouldRunCameraPreview())
        {
            var reason = ResolvePreviewPausedReason();
            _ = StopCameraPreviewImmediateAsync(reason);
            return;
        }

        var targetCam = SelectedCamera!;
        var targetId = targetCam.EffectiveSelector;
        if (_cameraPreview.IsRunning && string.Equals(_previewTargetCameraId, targetId, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        var gen = Interlocked.Increment(ref _previewGeneration);
        _previewTargetCameraId = targetId;
        _ = StartCameraPreviewAsync(targetCam, targetId, gen, delayMs);
    }

    private string ResolvePreviewPausedReason()
    {
        if (HasActiveCameraStream() || _isStartingCameraCast || _wasCameraStreaming)
        {
            return "投屏中，已暂停本地预览（优先保障投屏）";
        }
        if (_isWindowMinimized)
        {
            return "窗口已最小化，已暂停预览";
        }
        if (!IsCameraMode)
        {
            return "当前为屏幕投屏模式";
        }
        if (!IsCameraPreviewEnabled)
        {
            return "本地预览已关闭";
        }
        if (SelectedCamera is null)
        {
            return "未检测到可用摄像头";
        }
        return "未开启预览";
    }

    private async Task StartCameraPreviewAsync(CaptureCamera camera, string targetId, int generation, int delayMs)
    {
        try
        {
            if (delayMs > 0)
            {
                await Task.Delay(delayMs);
            }
            if (generation != Volatile.Read(ref _previewGeneration) || !ShouldRunCameraPreview())
            {
                return;
            }

            CameraPreviewStatusText = $"正在打开预览: {camera.Name}...";
            IsCameraPreviewActive = false;
            await _cameraPreview.StartAsync(camera.Id, camera.Name);

            if (generation != Volatile.Read(ref _previewGeneration) || !ShouldRunCameraPreview())
            {
                await _cameraPreview.StopAsync();
                return;
            }

            if (_cameraPreview.IsRunning)
            {
                CameraPreviewStatusText = $"预览中: {camera.Name}";
            }
        }
        catch (Exception ex)
        {
            _logger.Error($"启动摄像头预览失败: id={targetId}", ex);
            IsCameraPreviewActive = false;
            CameraPreviewStatusText = $"预览不可用：{ex.Message}";
        }
    }

    private async Task StopCameraPreviewImmediateAsync(string statusText)
    {
        _canAcceptPreviewFrames = false;
        Interlocked.Increment(ref _previewGeneration);
        _previewTargetCameraId = null;
        ClearPendingPreviewFrame();
        _previewFrameWidth = 0;
        _previewFrameHeight = 0;
        ResetPreviewRenderStats();
        IsCameraPreviewActive = false;
        CameraPreviewFrame = null;
        CameraPreviewStatusText = statusText;
        await _cameraPreview.StopAsync();
    }

    private void ClearPendingPreviewFrame()
    {
        var stale = Interlocked.Exchange(ref _pendingPreviewFrame, null);
        if (stale is not null)
        {
            _cameraPreview.ReleaseFrameBuffer(stale.Data);
        }
    }

    private void ResetPreviewRenderStats()
    {
        _previewRenderedFrames = 0;
        Interlocked.Exchange(ref _previewDroppedFrames, 0);
        _previewRenderTotalTicks = 0;
        _previewRenderMaxTicks = 0;
        _previewStatsWindowStartTicks = 0;
    }

    private void OnCameraPreviewFrameArrived(object? sender, CameraFrameEventArgs e)
    {
        if (!_canAcceptPreviewFrames)
        {
            return;
        }

        var buffer = e.TakeBuffer();
        if (buffer is null)
        {
            return;
        }

        var pending = new PendingPreviewFrame(buffer, e.Width, e.Height, e.Stride, Volatile.Read(ref _previewGeneration));
        var dropped = Interlocked.Exchange(ref _pendingPreviewFrame, pending);
        if (dropped is not null)
        {
            Interlocked.Increment(ref _previewDroppedFrames);
            _cameraPreview.ReleaseFrameBuffer(dropped.Data);
        }

        SchedulePreviewRender();
    }

    private void SchedulePreviewRender()
    {
        if (Interlocked.CompareExchange(ref _previewRenderScheduled, 1, 0) != 0)
        {
            return;
        }

        var dispatcher = Application.Current?.Dispatcher;
        if (dispatcher is null || dispatcher.HasShutdownStarted)
        {
            ClearPendingPreviewFrame();
            Interlocked.Exchange(ref _previewRenderScheduled, 0);
            return;
        }

        try
        {
            dispatcher.BeginInvoke(DispatcherPriority.Render, new Action(RenderPendingPreviewFrame));
        }
        catch
        {
            ClearPendingPreviewFrame();
            Interlocked.Exchange(ref _previewRenderScheduled, 0);
        }
    }

    private void RenderPendingPreviewFrame()
    {
        try
        {
            var frame = Interlocked.Exchange(ref _pendingPreviewFrame, null);
            if (frame is null)
            {
                return;
            }

            try
            {
                if (frame.Generation != Volatile.Read(ref _previewGeneration) || !ShouldRunCameraPreview())
                {
                    return;
                }

                var renderStartTicks = Stopwatch.GetTimestamp();
                if (_cameraPreviewFrame is null ||
                    _cameraPreviewFrame.PixelWidth != frame.Width ||
                    _cameraPreviewFrame.PixelHeight != frame.Height)
                {
                    var bmp = new WriteableBitmap(frame.Width, frame.Height, 96, 96, PixelFormats.Bgr32, null);
                    CameraPreviewFrame = bmp;
                }

                // 直接锁定 BackBuffer 并整块拷贝，避免 WritePixels 内部额外复制与校验开销
                var targetBmp = _cameraPreviewFrame!;
                targetBmp.Lock();
                try
                {
                    var dstStride = targetBmp.BackBufferStride;
                    var dstPtr = targetBmp.BackBuffer;
                    if (dstStride == frame.Stride)
                    {
                        Marshal.Copy(frame.Data, 0, dstPtr, frame.Stride * frame.Height);
                    }
                    else
                    {
                        var rowBytes = Math.Min(frame.Stride, dstStride);
                        for (var y = 0; y < frame.Height; y++)
                        {
                            Marshal.Copy(frame.Data, y * frame.Stride, IntPtr.Add(dstPtr, y * dstStride), rowBytes);
                        }
                    }

                    targetBmp.AddDirtyRect(new Int32Rect(0, 0, frame.Width, frame.Height));
                }
                finally
                {
                    targetBmp.Unlock();
                }

                var renderElapsedTicks = Stopwatch.GetTimestamp() - renderStartTicks;
                if (_previewStatsWindowStartTicks == 0)
                {
                    _previewStatsWindowStartTicks = renderStartTicks;
                }
                _previewRenderedFrames++;
                _previewRenderTotalTicks += renderElapsedTicks;
                if (renderElapsedTicks > _previewRenderMaxTicks)
                {
                    _previewRenderMaxTicks = renderElapsedTicks;
                }

                if (!IsCameraPreviewActive || _previewFrameWidth != frame.Width || _previewFrameHeight != frame.Height)
                {
                    _previewFrameWidth = frame.Width;
                    _previewFrameHeight = frame.Height;
                    IsCameraPreviewActive = true;
                    if (SelectedCamera is not null)
                    {
                        CameraPreviewStatusText = $"预览中: {SelectedCamera.Name} ({frame.Width}x{frame.Height})";
                    }
                }

                LogPreviewRenderStatsIfDue(frame.Width, frame.Height);
            }
            finally
            {
                _cameraPreview.ReleaseFrameBuffer(frame.Data);
            }
        }
        catch (Exception ex)
        {
            _logger.Error("渲染摄像头预览帧失败", ex);
        }
        finally
        {
            Interlocked.Exchange(ref _previewRenderScheduled, 0);
            if (_canAcceptPreviewFrames && Volatile.Read(ref _pendingPreviewFrame) is not null)
            {
                SchedulePreviewRender();
            }
        }
    }

    private void LogPreviewRenderStatsIfDue(int width, int height)
    {
        var nowTicks = Stopwatch.GetTimestamp();
        var elapsedMs = (nowTicks - _previewStatsWindowStartTicks) * 1000.0 / Stopwatch.Frequency;
        if (elapsedMs < PreviewStatsLogIntervalMs)
        {
            return;
        }

        var rendered = _previewRenderedFrames;
        var dropped = Interlocked.Exchange(ref _previewDroppedFrames, 0);
        var fps = rendered * 1000.0 / elapsedMs;
        var avgRenderMs = rendered > 0 ? (_previewRenderTotalTicks * 1000.0 / Stopwatch.Frequency) / rendered : 0.0;
        var maxRenderMs = _previewRenderMaxTicks * 1000.0 / Stopwatch.Frequency;

        _logger.Info(
            $"摄像头预览渲染统计: size={width}x{height}, uiFps={fps:0.0}, rendered={rendered}, " +
            $"dropped={dropped}, avgRenderMs={avgRenderMs:0.00}, maxRenderMs={maxRenderMs:0.00}");

        _previewStatsWindowStartTicks = nowTicks;
        _previewRenderedFrames = 0;
        _previewRenderTotalTicks = 0;
        _previewRenderMaxTicks = 0;
    }

    private void OnCameraPreviewFailed(object? sender, string message)
    {
        var dispatcher = Application.Current?.Dispatcher;
        if (dispatcher is null || dispatcher.HasShutdownStarted)
        {
            return;
        }

        dispatcher.BeginInvoke(() =>
        {
            ClearPendingPreviewFrame();
            _previewFrameWidth = 0;
            _previewFrameHeight = 0;
            ResetPreviewRenderStats();
            IsCameraPreviewActive = false;
            CameraPreviewFrame = null;
            CameraPreviewStatusText = $"预览不可用：{message}";
        });
    }

    private void SyncStreamAliases()
    {
        if (Streams.Count == 0)
        {
            return;
        }

        var snapshot = Streams.ToList();
        var selectedIp = SelectedStream?.DeviceIp;
        Streams.Clear();
        foreach (var stream in snapshot)
        {
            stream.CustomAlias = !string.IsNullOrWhiteSpace(stream.Device) && _deviceAliases.TryGetValue(stream.Device, out var alias)
                ? alias
                : null;
            Streams.Add(stream);
        }
        if (!string.IsNullOrWhiteSpace(selectedIp))
        {
            SelectedStream = Streams.FirstOrDefault(s =>
                string.Equals(s.DeviceIp, selectedIp, StringComparison.OrdinalIgnoreCase));
        }
        _lastStreamsSignature = BuildStreamsSignature(Streams);
    }

    private async Task CheckAndPromptCredentialAsync(DaemonResponse resp)
    {
        if (CredentialRequested is null || _isCredentialDialogOpen)
        {
            return;
        }

        var waitingStream = resp.Streams.FirstOrDefault(s =>
            string.Equals(s.State, "pin_required", StringComparison.OrdinalIgnoreCase));

        var needsPrompt = string.Equals(resp.State, "pin_required", StringComparison.OrdinalIgnoreCase)
            || resp.NeedsPin
            || resp.NeedsCredential
            || waitingStream is not null;

        if (!needsPrompt)
        {
            _promptedPinTargets.Clear();
            return;
        }

        var targetIp = waitingStream?.DeviceIp ?? resp.DeviceIp ?? "default";
        if (_promptedPinTargets.Contains(targetIp))
        {
            return;
        }

        _promptedPinTargets.Add(targetIp);
        var rawName = waitingStream?.Device ?? resp.Device ?? targetIp;
        var displayName = _deviceAliases.TryGetValue(rawName, out var alias) ? alias : rawName;
        var request = new CredentialPromptRequest
        {
            TargetLabel = displayName,
            TargetIp = targetIp,
            CredentialKind = waitingStream?.CredentialKind ?? resp.CredentialKind ?? "pin"
        };

        _logger.Info($"检测到设备需要认证: target={request.TargetIp}, kind={request.CredentialKind}");
        string? secret;
        _isCredentialDialogOpen = true;
        try
        {
            secret = await CredentialRequested.Invoke(request);
        }
        finally
        {
            _isCredentialDialogOpen = false;
        }

        if (string.IsNullOrWhiteSpace(secret))
        {
            _logger.Info($"用户取消了认证输入: target={request.TargetIp}");
            StatusBanner = "已取消输入，可点击右上角「输入密码/PIN」重新输入。";
            return;
        }

        var pinResult = !string.IsNullOrWhiteSpace(waitingStream?.DeviceIp)
            ? await _cli.ConnectAsync(DoubletakePath, waitingStream!.DeviceIp, null, null, secret)
            : await _cli.SubmitPinAsync(DoubletakePath, secret);

        if (pinResult.Success)
        {
            if (pinResult.Data is not null)
            {
                ApplyStatusResponse(pinResult.Data);
            }
            StatusBanner = "已提交认证凭据，正在继续连接...";
        }
        else
        {
            _promptedPinTargets.Remove(targetIp);
            _logger.Warn($"提交认证凭据失败: target={targetIp}, error={pinResult.ErrorMessage}");
            StatusBanner = $"认证提交失败：{pinResult.ErrorMessage}";
        }
    }

    private void BrowseExe()
    {
        var picked = BrowseExeRequested?.Invoke();
        if (!string.IsNullOrWhiteSpace(picked))
        {
            DoubletakePath = picked;
            _logger.Info($"用户选择 doubletake.exe: {picked}");
            StatusBanner = $"已选择可执行文件：{picked}";
        }
    }

    private void RebuildLogTextNow()
    {
        _logText = string.Join(Environment.NewLine, _logger.Entries);
        _logTextDirty = false;
        OnPropertyChanged(nameof(LogText));
    }

    private void CopyLogs()
    {
        var text = string.Join(Environment.NewLine, _logger.Entries);
        if (string.IsNullOrEmpty(text))
        {
            return;
        }

        try
        {
            Clipboard.SetText(text);
            StatusBanner = "已复制运行日志到剪贴板。";
        }
        catch (Exception ex)
        {
            _logger.Error("复制运行日志到剪贴板失败", ex);
            StatusBanner = $"复制日志失败：{ex.Message}";
        }
    }

    private void OpenLogFolder()
    {
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = _logger.LogDirectory,
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            _logger.Error("打开日志目录失败", ex);
        }
    }

    private void SeedDefaultDisplays(string savedSelector)
    {
        Displays.Add(new CaptureDisplay { SelectorValue = string.Empty, CustomLabel = "默认（Daemon 配置 / 主屏）" });
        Displays.Add(new CaptureDisplay { SelectorValue = "primary", CustomLabel = "主显示器 (primary)" });
        Displays.Add(new CaptureDisplay { SelectorValue = "secondary", CustomLabel = "第一块副屏 (secondary)" });

        SelectedDisplay = Displays.FirstOrDefault(d =>
            string.Equals(d.EffectiveSelector, savedSelector, StringComparison.OrdinalIgnoreCase))
            ?? Displays[0];
    }

    private void SaveSettings()
    {
        if (_suppressSave)
        {
            return;
        }

        _settingsStore.Save(new GuiSettings
        {
            DoubletakeExePath = DoubletakePath,
            VideoSourceMode = _videoSourceMode,
            DisplaySelector = SelectedDisplay?.EffectiveSelector ?? string.Empty,
            CameraSelector = SelectedCamera?.EffectiveSelector ?? _savedCameraSelector,
            AudioSourceMode = _audioSourceMode,
            MicSelector = SelectedMic?.EffectiveSelector ?? _savedMicSelector,
            Resolution = Resolution,
            Fps = Fps,
            NoAudio = IsNoAudioMode,
            DebugLogging = DebugLogging,
            FavoriteDeviceNames = _favoriteNames.OrderBy(n => n, StringComparer.OrdinalIgnoreCase).ToList(),
            DeviceAliases = new Dictionary<string, string>(_deviceAliases, StringComparer.OrdinalIgnoreCase)
        });
    }

    private void RefreshCommandStates()
    {
        ToggleDaemonCommand?.RaiseCanExecuteChanged();
        RefreshSourcesCommand?.RaiseCanExecuteChanged();
        DiscoverDevicesCommand?.RaiseCanExecuteChanged();
        ConnectCommand?.RaiseCanExecuteChanged();
        SubmitCredentialManualCommand?.RaiseCanExecuteChanged();
        DisconnectSelectedCommand?.RaiseCanExecuteChanged();
        DisconnectAllCommand?.RaiseCanExecuteChanged();
        MuteCommand?.RaiseCanExecuteChanged();
        UnmuteCommand?.RaiseCanExecuteChanged();
        ApplyVolumeCommand?.RaiseCanExecuteChanged();
    }
}

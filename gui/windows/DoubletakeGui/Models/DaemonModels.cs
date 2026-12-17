using System.ComponentModel;
using System.Runtime.CompilerServices;
using System.Text.Json.Serialization;

namespace DoubletakeGui.Models;

/// <summary>
/// 对应 internal/daemon/daemon.go 中的 Response 结构体。
/// </summary>
public sealed class DaemonResponse
{
    [JsonPropertyName("shared_audio")]
    public SharedAudioStats? SharedAudio { get; set; }

    [JsonPropertyName("video_encoders")]
    public int VideoEncoders { get; set; }

    [JsonPropertyName("playout_latency_ms")]
    public long PlayoutLatencyMs { get; set; }

    [JsonPropertyName("ok")]
    public bool Ok { get; set; }

    [JsonPropertyName("state")]
    public string State { get; set; } = string.Empty;

    [JsonPropertyName("device")]
    public string? Device { get; set; }

    [JsonPropertyName("device_ip")]
    public string? DeviceIp { get; set; }

    [JsonPropertyName("has_audio")]
    public bool HasAudio { get; set; }

    [JsonPropertyName("audio_muted")]
    public bool AudioMuted { get; set; }

    [JsonPropertyName("volume_db")]
    public double? VolumeDb { get; set; }

    [JsonPropertyName("needs_pin")]
    public bool NeedsPin { get; set; }

    [JsonPropertyName("needs_credential")]
    public bool NeedsCredential { get; set; }

    [JsonPropertyName("credential_kind")]
    public string? CredentialKind { get; set; }

    [JsonPropertyName("error")]
    public string? Error { get; set; }

    [JsonPropertyName("display")]
    public string? Display { get; set; }

    [JsonPropertyName("camera")]
    public string? Camera { get; set; }

    [JsonPropertyName("audio_source")]
    public string? AudioSource { get; set; }

    [JsonPropertyName("mic")]
    public string? Mic { get; set; }

    [JsonPropertyName("displays")]
    public List<CaptureDisplay> Displays { get; set; } = [];

    [JsonPropertyName("cameras")]
    public List<CaptureCamera> Cameras { get; set; } = [];

    [JsonPropertyName("microphones")]
    public List<AudioInputDevice> Microphones { get; set; } = [];

    [JsonPropertyName("devices")]
    public List<DeviceInfo> Devices { get; set; } = [];

    [JsonPropertyName("streams")]
    public List<StreamInfo> Streams { get; set; } = [];
}

public sealed class SharedAudioStats
{
    [JsonPropertyName("sources")]
    public int Sources { get; set; }

    [JsonPropertyName("encoders")]
    public int Encoders { get; set; }

    [JsonPropertyName("receivers")]
    public int Receivers { get; set; }
}

/// <summary>
/// 对应 internal/airplay/display.go 中的 CaptureDisplay。
/// </summary>
public sealed class CaptureDisplay
{
    [JsonPropertyName("index")]
    public int Index { get; set; }

    [JsonPropertyName("id")]
    public string Id { get; set; } = string.Empty;

    [JsonPropertyName("name")]
    public string Name { get; set; } = string.Empty;

    [JsonPropertyName("primary")]
    public bool Primary { get; set; }

    [JsonPropertyName("x")]
    public int X { get; set; }

    [JsonPropertyName("y")]
    public int Y { get; set; }

    [JsonPropertyName("width")]
    public int Width { get; set; }

    [JsonPropertyName("height")]
    public int Height { get; set; }

    /// <summary>
    /// 传给 -display 的选择器。空字符串表示默认（不传 -display）。
    /// </summary>
    [JsonIgnore]
    public string SelectorValue { get; init; } = string.Empty;

    [JsonIgnore]
    public string? CustomLabel { get; init; }

    [JsonIgnore]
    public string DisplayLabel
    {
        get
        {
            if (!string.IsNullOrWhiteSpace(CustomLabel))
            {
                return CustomLabel;
            }

            var role = Primary ? "主屏" : "副屏";
            var title = string.IsNullOrWhiteSpace(Name) ? Id : Name;
            return $"[{Index}] {title} ({Width}x{Height}, {role})";
        }
    }

    public string EffectiveSelector => !string.IsNullOrEmpty(SelectorValue) ? SelectorValue : Id;
}

/// <summary>
/// 对应 internal/airplay/camera.go 中的 CaptureCamera。
/// </summary>
public sealed class CaptureCamera
{
    [JsonPropertyName("index")]
    public int Index { get; set; }

    [JsonPropertyName("id")]
    public string Id { get; set; } = string.Empty;

    [JsonPropertyName("name")]
    public string Name { get; set; } = string.Empty;

    [JsonIgnore]
    public string SelectorValue { get; init; } = string.Empty;

    [JsonIgnore]
    public string? CustomLabel { get; init; }

    [JsonIgnore]
    public string DisplayLabel
    {
        get
        {
            if (!string.IsNullOrWhiteSpace(CustomLabel))
            {
                return CustomLabel;
            }

            var title = string.IsNullOrWhiteSpace(Name) ? Id : Name;
            return $"[{Index}] {title}";
        }
    }

    public string EffectiveSelector => !string.IsNullOrEmpty(SelectorValue) ? SelectorValue : (!string.IsNullOrEmpty(Id) ? Id : Name);
}

/// <summary>
/// 对应 internal/airplay/microphone.go 中的 AudioInputDevice。
/// </summary>
public sealed class AudioInputDevice
{
    [JsonPropertyName("index")]
    public int Index { get; set; }

    [JsonPropertyName("id")]
    public string Id { get; set; } = string.Empty;

    [JsonPropertyName("name")]
    public string Name { get; set; } = string.Empty;

    [JsonPropertyName("default")]
    public bool Default { get; set; }

    [JsonIgnore]
    public string SelectorValue { get; init; } = string.Empty;

    [JsonIgnore]
    public string? CustomLabel { get; init; }

    [JsonIgnore]
    public string DisplayLabel
    {
        get
        {
            if (!string.IsNullOrWhiteSpace(CustomLabel))
            {
                return CustomLabel;
            }

            var title = string.IsNullOrWhiteSpace(Name) ? Id : Name;
            return Default ? $"[{Index}] {title} [默认]" : $"[{Index}] {title}";
        }
    }

    public string EffectiveSelector => !string.IsNullOrEmpty(SelectorValue) ? SelectorValue : (!string.IsNullOrEmpty(Id) ? Id : Name);
}

/// <summary>
/// 对应 internal/daemon/daemon.go 中的 DeviceInfo。
/// </summary>
public sealed class DeviceInfo : INotifyPropertyChanged
{
    private bool _isFavorite;
    private string? _customAlias;

    public event PropertyChangedEventHandler? PropertyChanged;

    [JsonPropertyName("name")]
    public string Name { get; set; } = string.Empty;

    [JsonPropertyName("model")]
    public string Model { get; set; } = string.Empty;

    [JsonPropertyName("ip")]
    public string Ip { get; set; } = string.Empty;

    [JsonPropertyName("port")]
    public int Port { get; set; }

    [JsonPropertyName("device_id")]
    public string DeviceId { get; set; } = string.Empty;

    [JsonPropertyName("audio_only")]
    public bool AudioOnly { get; set; }

    [JsonIgnore]
    public bool IsFavorite
    {
        get => _isFavorite;
        set
        {
            if (_isFavorite == value)
            {
                return;
            }
            _isFavorite = value;
            OnPropertyChanged();
            OnPropertyChanged(nameof(FavoriteGlyph));
        }
    }

    [JsonIgnore]
    public string FavoriteGlyph => IsFavorite ? "★" : "☆";

    [JsonIgnore]
    public string? CustomAlias
    {
        get => _customAlias;
        set
        {
            var normalized = string.IsNullOrWhiteSpace(value) ? null : value.Trim();
            if (string.Equals(_customAlias, normalized, StringComparison.Ordinal))
            {
                return;
            }
            _customAlias = normalized;
            OnPropertyChanged();
            OnPropertyChanged(nameof(DisplayName));
            OnPropertyChanged(nameof(Subtitle));
        }
    }

    [JsonIgnore]
    public string DisplayName => string.IsNullOrWhiteSpace(CustomAlias) ? Name : CustomAlias;

    [JsonIgnore]
    public string Subtitle
    {
        get
        {
            var baseInfo = AudioOnly
                ? $"{Ip}:{Port}  •  纯音频  •  {Model}"
                : $"{Ip}:{Port}  •  {Model}";
            return string.IsNullOrWhiteSpace(CustomAlias)
                ? baseInfo
                : $"原名: {Name}  •  {baseInfo}";
        }
    }

    private void OnPropertyChanged([CallerMemberName] string? propertyName = null)
        => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));
}

/// <summary>
/// 对应 internal/daemon/daemon.go 中的 StreamInfo。
/// </summary>
public sealed class StreamInfo
{
    [JsonPropertyName("device")]
    public string Device { get; set; } = string.Empty;

    [JsonPropertyName("device_ip")]
    public string DeviceIp { get; set; } = string.Empty;

    [JsonPropertyName("state")]
    public string State { get; set; } = string.Empty;

    [JsonPropertyName("display")]
    public string? Display { get; set; }

    [JsonPropertyName("camera")]
    public string? Camera { get; set; }

    [JsonPropertyName("audio_source")]
    public string? AudioSource { get; set; }

    [JsonPropertyName("mic")]
    public string? Mic { get; set; }

    [JsonPropertyName("no_audio")]
    public bool NoAudio { get; set; }

    [JsonPropertyName("audio_only")]
    public bool AudioOnly { get; set; }

    [JsonPropertyName("has_audio")]
    public bool HasAudio { get; set; }

    [JsonPropertyName("audio_muted")]
    public bool AudioMuted { get; set; }

    [JsonPropertyName("credential_kind")]
    public string? CredentialKind { get; set; }

    [JsonPropertyName("width")]
    public int Width { get; set; }

    [JsonPropertyName("height")]
    public int Height { get; set; }

    [JsonPropertyName("fps")]
    public int Fps { get; set; }

    [JsonPropertyName("codec")]
    public string? Codec { get; set; }

    [JsonPropertyName("bitrate_kbps")]
    public int BitrateKbps { get; set; }

    [JsonPropertyName("encoder")]
    public string? Encoder { get; set; }

    [JsonPropertyName("hardware_encoded")]
    public bool HardwareEncoded { get; set; }

    [JsonPropertyName("adaptive")]
    public bool Adaptive { get; set; }

    [JsonPropertyName("estimated_bandwidth_kbps")]
    public int EstimatedBandwidthKbps { get; set; }

    [JsonPropertyName("audio_lead_ms")]
    public long AudioLeadMs { get; set; }

    [JsonPropertyName("video_lead_ms")]
    public long VideoLeadMs { get; set; }

    [JsonPropertyName("protocol")]
    public string? Protocol { get; set; }

    [JsonPropertyName("media_source")]
    public string? MediaSource { get; set; }

    [JsonIgnore]
    public string? CustomAlias { get; set; }

    [JsonIgnore]
    public string DisplayDeviceName => string.IsNullOrWhiteSpace(CustomAlias) ? Device : $"{CustomAlias} ({Device})";

    [JsonIgnore]
    public string StateLabel => State switch
    {
        "streaming" => "投屏中",
        "connecting" => "连接中",
        "pin_required" => "等待认证",
        "idle" => "空闲",
        _ => State
    };

    [JsonIgnore]
    public string VideoSummary
    {
        get
        {
            if (AudioOnly)
            {
                return "纯音频";
            }

            var res = Width > 0 && Height > 0 ? $"{Width}x{Height}@{Fps}fps" : "-";
            var enc = string.IsNullOrWhiteSpace(Encoder) ? (Codec ?? "-") : $"{Codec}/{Encoder}";
            var br = BitrateKbps > 0 ? $"{BitrateKbps} kbps" : "自动码率";
            return $"{res}  •  {enc}  •  {br}";
        }
    }

    [JsonIgnore]
    public string DisplaySummary => string.IsNullOrWhiteSpace(Display) ? "默认屏幕" : Display;

    [JsonIgnore]
    public string SourceSummary
    {
        get
        {
            if (AudioOnly)
            {
                return "纯音频会话";
            }
            if (!string.IsNullOrWhiteSpace(MediaSource))
            {
                return $"媒体: {MediaSource}";
            }
            if (!string.IsNullOrWhiteSpace(Camera))
            {
                return $"摄像头: {Camera}";
            }
            return $"屏幕: {DisplaySummary}";
        }
    }

    [JsonIgnore]
    public string AudioSummary
    {
        get
        {
            if (NoAudio || !HasAudio)
            {
                return "无音频";
            }
            var sourceLabel = string.Equals(AudioSource, "mic", StringComparison.OrdinalIgnoreCase)
                ? (string.IsNullOrWhiteSpace(Mic) ? "麦克风(默认)" : $"麦克风: {Mic}")
                : "系统声音";
            return AudioMuted
                ? $"{sourceLabel} • 已静音"
                : $"{sourceLabel} • 延迟 A:{AudioLeadMs}ms / V:{VideoLeadMs}ms";
        }
    }
}

/// <summary>
/// 封装 doubletake ctl 命令行调用结果。
/// </summary>
public sealed class CliResult<T>
{
    public bool Success { get; init; }
    public int ExitCode { get; init; }
    public string StdOut { get; init; } = string.Empty;
    public string StdErr { get; init; } = string.Empty;
    public T? Data { get; init; }
    public string? ErrorMessage { get; init; }
}

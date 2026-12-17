using System.IO;
using System.Text.Json;

namespace DoubletakeGui.Services;

public sealed class GuiSettings
{
    public string DoubletakeExePath { get; set; } = string.Empty;
    public string VideoSourceMode { get; set; } = "display";
    public string DisplaySelector { get; set; } = string.Empty;
    public string CameraSelector { get; set; } = string.Empty;
    public string AudioSourceMode { get; set; } = string.Empty;
    public string MicSelector { get; set; } = string.Empty;
    public string Resolution { get; set; } = "max";
    public int Fps { get; set; } = 30;
    public bool NoAudio { get; set; }
    public bool DebugLogging { get; set; }
    public List<string> FavoriteDeviceNames { get; set; } = [];
    public Dictionary<string, string> DeviceAliases { get; set; } = [];
}

/// <summary>
/// 读写 %LocalAppData%\doubletake-gui\settings.json。
/// </summary>
public sealed class SettingsStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true
    };

    private readonly AppLogger _logger;
    private readonly string _settingsPath;

    public SettingsStore(AppLogger logger)
    {
        _logger = logger;
        _settingsPath = Path.Combine(logger.LogDirectory, "settings.json");
    }

    public GuiSettings Load()
    {
        try
        {
            if (!File.Exists(_settingsPath))
            {
                _logger.Info($"未找到配置文件，使用默认配置: path={_settingsPath}");
                return new GuiSettings();
            }

            var json = File.ReadAllText(_settingsPath);
            var settings = JsonSerializer.Deserialize<GuiSettings>(json) ?? new GuiSettings();
            if (string.IsNullOrWhiteSpace(settings.VideoSourceMode))
            {
                settings.VideoSourceMode = "display";
            }
            if (string.IsNullOrWhiteSpace(settings.AudioSourceMode))
            {
                settings.AudioSourceMode = settings.NoAudio ? "none" : "monitor";
            }
            _logger.Info($"已加载配置: exe={settings.DoubletakeExePath}, videoMode={settings.VideoSourceMode}, display={settings.DisplaySelector}, camera={settings.CameraSelector}, audioMode={settings.AudioSourceMode}, mic={settings.MicSelector}, res={settings.Resolution}, fps={settings.Fps}");
            return settings;
        }
        catch (Exception ex)
        {
            _logger.Error($"读取配置失败，回退默认配置: path={_settingsPath}", ex);
            return new GuiSettings();
        }
    }

    public void Save(GuiSettings settings)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_settingsPath)!);
            var json = JsonSerializer.Serialize(settings, JsonOptions);
            File.WriteAllText(_settingsPath, json);
            _logger.Info($"已保存配置: exe={settings.DoubletakeExePath}, videoMode={settings.VideoSourceMode}, display={settings.DisplaySelector}, camera={settings.CameraSelector}, audioMode={settings.AudioSourceMode}, mic={settings.MicSelector}, res={settings.Resolution}, fps={settings.Fps}, debug={settings.DebugLogging}");
        }
        catch (Exception ex)
        {
            _logger.Error($"保存配置失败: path={_settingsPath}", ex);
        }
    }
}

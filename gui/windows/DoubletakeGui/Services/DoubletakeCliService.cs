using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Text;
using System.Text.Json;
using DoubletakeGui.Models;

namespace DoubletakeGui.Services;

/// <summary>
/// 通过命令行管理 doubletake.exe 守护进程并调用 doubletake ctl 子命令。
/// </summary>
public sealed class DoubletakeCliService : IDisposable
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true
    };

    private readonly AppLogger _logger;
    private readonly SemaphoreSlim _daemonLock = new(1, 1);
    private Process? _ownedDaemonProcess;

    public bool OwnsDaemonProcess => _ownedDaemonProcess is { HasExited: false };

    public DoubletakeCliService(AppLogger logger)
    {
        _logger = logger;
    }

    public string ResolveDefaultExePath(string? configuredPath)
    {
        if (!string.IsNullOrWhiteSpace(configuredPath) && File.Exists(configuredPath))
        {
            return configuredPath;
        }

        var baseDir = AppContext.BaseDirectory;
        var candidates = new List<string>
        {
            Path.Combine(baseDir, "doubletake.exe"),
            Path.Combine(Directory.GetCurrentDirectory(), "doubletake.exe"),
            Path.Combine(Directory.GetCurrentDirectory(), "bin", "doubletake.exe")
        };

        var dir = new DirectoryInfo(baseDir);
        for (var i = 0; i < 6 && dir is not null; i++, dir = dir.Parent)
        {
            candidates.Add(Path.Combine(dir.FullName, "doubletake.exe"));
            candidates.Add(Path.Combine(dir.FullName, "bin", "doubletake.exe"));
        }

        foreach (var candidate in candidates.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            if (File.Exists(candidate))
            {
                _logger.Info($"自动定位到 doubletake.exe: {candidate}");
                return candidate;
            }
        }

        var pathEnv = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrWhiteSpace(pathEnv))
        {
            foreach (var segment in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            {
                var fullPath = Path.Combine(segment.Trim(), "doubletake.exe");
                if (File.Exists(fullPath))
                {
                    _logger.Info($"从 PATH 定位到 doubletake.exe: {fullPath}");
                    return fullPath;
                }
            }
        }

        return configuredPath ?? string.Empty;
    }

    public async Task<CliResult<DaemonResponse>> EnsureDaemonRunningAsync(
        string exePath,
        string? defaultDisplay = null,
        string? resolution = null,
        int fps = 30,
        bool noAudio = false,
        bool debug = false,
        CancellationToken ct = default)
    {
        await _daemonLock.WaitAsync(ct);
        try
        {
            if (!File.Exists(exePath))
            {
                var msg = $"未找到 doubletake.exe: {exePath}";
                _logger.Warn(msg);
                return new CliResult<DaemonResponse> { Success = false, ExitCode = -1, ErrorMessage = msg };
            }

            var probe = await GetStatusAsync(exePath, ct);
            if (probe.Success && probe.Data is { Ok: true })
            {
                _logger.Info($"检测到已有 doubletake daemon 正在运行，复用现有实例: state={probe.Data.State}");
                return probe;
            }

            var startInfo = new ProcessStartInfo
            {
                FileName = exePath,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8,
                WorkingDirectory = Path.GetDirectoryName(exePath) ?? AppContext.BaseDirectory
            };

            startInfo.ArgumentList.Add("-daemonize");
            if (!string.IsNullOrWhiteSpace(defaultDisplay))
            {
                startInfo.ArgumentList.Add("-display");
                startInfo.ArgumentList.Add(defaultDisplay);
            }
            if (!string.IsNullOrWhiteSpace(resolution) && !string.Equals(resolution, "max", StringComparison.OrdinalIgnoreCase))
            {
                startInfo.ArgumentList.Add("-resolution");
                startInfo.ArgumentList.Add(resolution);
            }
            if (fps > 0 && fps != 30)
            {
                startInfo.ArgumentList.Add("-fps");
                startInfo.ArgumentList.Add(fps.ToString(CultureInfo.InvariantCulture));
            }
            if (noAudio)
            {
                startInfo.ArgumentList.Add("-no-audio");
            }
            if (debug)
            {
                startInfo.ArgumentList.Add("-debug");
            }

            _logger.Info($"启动 daemon: {exePath} {string.Join(' ', startInfo.ArgumentList)}");

            var process = new Process { StartInfo = startInfo, EnableRaisingEvents = true };
            process.OutputDataReceived += (_, e) =>
            {
                if (!string.IsNullOrWhiteSpace(e.Data))
                {
                    _logger.Info($"[daemon stdout] {e.Data}");
                }
            };
            process.ErrorDataReceived += (_, e) =>
            {
                if (!string.IsNullOrWhiteSpace(e.Data))
                {
                    _logger.Info($"[daemon] {e.Data}");
                }
            };
            process.Exited += (_, _) =>
            {
                _logger.Warn($"由 GUI 启动的 daemon 已退出，ExitCode={process.ExitCode}");
            };

            if (!process.Start())
            {
                return new CliResult<DaemonResponse>
                {
                    Success = false,
                    ExitCode = -1,
                    ErrorMessage = "启动 doubletake daemon 进程失败"
                };
            }

            process.BeginOutputReadLine();
            process.BeginErrorReadLine();
            _ownedDaemonProcess = process;

            var deadline = DateTime.UtcNow.AddSeconds(8);
            CliResult<DaemonResponse>? lastResult = null;
            while (DateTime.UtcNow < deadline)
            {
                ct.ThrowIfCancellationRequested();
                if (process.HasExited)
                {
                    var exitMsg = $"daemon 启动后立即退出 (ExitCode={process.ExitCode})";
                    _logger.Error(exitMsg);
                    return new CliResult<DaemonResponse>
                    {
                        Success = false,
                        ExitCode = process.ExitCode,
                        ErrorMessage = exitMsg
                    };
                }

                lastResult = await GetStatusAsync(exePath, ct);
                if (lastResult.Success && lastResult.Data is { Ok: true })
                {
                    _logger.Info($"daemon 就绪: pid={process.Id}, state={lastResult.Data.State}");
                    return lastResult;
                }

                await Task.Delay(250, ct);
            }

            var timeoutMsg = lastResult?.ErrorMessage ?? "等待 daemon 控制 Socket 就绪超时 (8s)";
            _logger.Warn(timeoutMsg);
            return new CliResult<DaemonResponse>
            {
                Success = false,
                ExitCode = lastResult?.ExitCode ?? -1,
                ErrorMessage = timeoutMsg
            };
        }
        catch (Exception ex)
        {
            _logger.Error("启动 daemon 异常", ex);
            return new CliResult<DaemonResponse>
            {
                Success = false,
                ExitCode = -1,
                ErrorMessage = ex.Message
            };
        }
        finally
        {
            _daemonLock.Release();
        }
    }

    public async Task StopOwnedDaemonAsync(string exePath)
    {
        await _daemonLock.WaitAsync();
        try
        {
            var process = _ownedDaemonProcess;
            _ownedDaemonProcess = null;

            if (process is null)
            {
                return;
            }

            if (File.Exists(exePath))
            {
                try
                {
                    await DisconnectAsync(exePath, null, CancellationToken.None);
                }
                catch (Exception ex)
                {
                    _logger.Warn($"停止 daemon 前断开投屏失败: {ex.Message}");
                }
            }

            if (!process.HasExited)
            {
                _logger.Info($"正在终止由 GUI 启动的 daemon 进程: pid={process.Id}");
                try
                {
                    process.Kill(entireProcessTree: true);
                    await process.WaitForExitAsync();
                }
                catch (Exception ex)
                {
                    _logger.Error($"终止 daemon 进程失败: pid={process.Id}", ex);
                }
            }

            process.Dispose();
        }
        finally
        {
            _daemonLock.Release();
        }
    }

    public Task<CliResult<DaemonResponse>> GetStatusAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "status"], logSuccess: false, ct: ct);

    public Task<CliResult<DaemonResponse>> DiscoverAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "discover"], logSuccess: true, ct: ct);

    public Task<CliResult<DaemonResponse>> GetDevicesAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "devices"], logSuccess: false, ct: ct);

    public Task<CliResult<DaemonResponse>> GetDisplaysAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "displays"], logSuccess: true, ct: ct);

    public Task<CliResult<DaemonResponse>> ConnectAsync(
        string exePath,
        string target,
        string? displaySelector,
        string? deviceId,
        string? pin,
        CancellationToken ct = default)
    {
        var args = new List<string> { "ctl", "connect" };
        if (!string.IsNullOrWhiteSpace(displaySelector))
        {
            args.Add("-display");
            args.Add(displaySelector);
        }
        if (!string.IsNullOrWhiteSpace(deviceId))
        {
            args.Add("-device-id");
            args.Add(deviceId);
        }
        if (!string.IsNullOrWhiteSpace(target))
        {
            args.Add(target);
        }
        if (!string.IsNullOrWhiteSpace(pin))
        {
            args.Add(pin);
        }

        var maskedIndex = !string.IsNullOrWhiteSpace(pin) ? args.Count - 1 : -1;
        return RunCtlAsync(exePath, args, logSuccess: true, maskedArgIndex: maskedIndex, ct: ct);
    }

    public Task<CliResult<DaemonResponse>> SubmitPinAsync(string exePath, string pin, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "pin", pin], logSuccess: true, maskedArgIndex: 2, ct: ct);

    public Task<CliResult<DaemonResponse>> DisconnectAsync(string exePath, string? target = null, CancellationToken ct = default)
    {
        var args = string.IsNullOrWhiteSpace(target)
            ? new[] { "ctl", "disconnect" }
            : new[] { "ctl", "disconnect", target };
        return RunCtlAsync(exePath, args, logSuccess: true, ct: ct);
    }

    public Task<CliResult<DaemonResponse>> MuteAsync(string exePath, string? target = null, CancellationToken ct = default)
    {
        var args = string.IsNullOrWhiteSpace(target)
            ? new[] { "ctl", "mute" }
            : new[] { "ctl", "mute", target };
        return RunCtlAsync(exePath, args, logSuccess: true, ct: ct);
    }

    public Task<CliResult<DaemonResponse>> UnmuteAsync(string exePath, string? target = null, CancellationToken ct = default)
    {
        var args = string.IsNullOrWhiteSpace(target)
            ? new[] { "ctl", "unmute" }
            : new[] { "ctl", "unmute", target };
        return RunCtlAsync(exePath, args, logSuccess: true, ct: ct);
    }

    public Task<CliResult<DaemonResponse>> SetVolumeAsync(string exePath, string target, double db, CancellationToken ct = default)
    {
        var formatted = db.ToString("0.0", CultureInfo.InvariantCulture);
        return RunCtlAsync(exePath, ["ctl", "volume", target, formatted], logSuccess: true, ct: ct);
    }

    private async Task<CliResult<DaemonResponse>> RunCtlAsync(
        string exePath,
        IReadOnlyList<string> args,
        bool logSuccess,
        int maskedArgIndex = -1,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath))
        {
            return new CliResult<DaemonResponse>
            {
                Success = false,
                ExitCode = -1,
                ErrorMessage = $"doubletake.exe 路径无效: {exePath}"
            };
        }

        var displayArgs = args.Select((a, idx) => idx == maskedArgIndex ? "******" : a);
        var commandSummary = $"doubletake.exe {string.Join(' ', displayArgs)}";
        var sw = Stopwatch.StartNew();

        try
        {
            var startInfo = new ProcessStartInfo
            {
                FileName = exePath,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8,
                WorkingDirectory = Path.GetDirectoryName(exePath) ?? AppContext.BaseDirectory
            };
            foreach (var arg in args)
            {
                startInfo.ArgumentList.Add(arg);
            }

            using var process = new Process { StartInfo = startInfo };
            if (!process.Start())
            {
                return new CliResult<DaemonResponse>
                {
                    Success = false,
                    ExitCode = -1,
                    ErrorMessage = $"无法启动命令: {commandSummary}"
                };
            }

            var stdoutTask = process.StandardOutput.ReadToEndAsync(ct);
            var stderrTask = process.StandardError.ReadToEndAsync(ct);
            await process.WaitForExitAsync(ct);

            var stdout = (await stdoutTask).Trim();
            var stderr = (await stderrTask).Trim();
            sw.Stop();

            DaemonResponse? parsed = null;
            if (!string.IsNullOrWhiteSpace(stdout))
            {
                try
                {
                    parsed = JsonSerializer.Deserialize<DaemonResponse>(stdout, JsonOptions);
                }
                catch (JsonException jsonEx)
                {
                    _logger.Error($"JSON 解析失败: cmd={commandSummary}, stdout={stdout}", jsonEx);
                }
            }

            var ok = process.ExitCode == 0 && (parsed is null || parsed.Ok);
            var errorMessage = parsed?.Error;
            if (string.IsNullOrWhiteSpace(errorMessage) && !ok)
            {
                errorMessage = !string.IsNullOrWhiteSpace(stderr)
                    ? stderr
                    : $"命令执行失败 (ExitCode={process.ExitCode})";
            }

            if (ok)
            {
                if (logSuccess)
                {
                    _logger.Info($"执行成功 ({sw.ElapsedMilliseconds}ms): {commandSummary}");
                }
            }
            else if (logSuccess || !IsExpectedStoppedDaemonProbe(args, errorMessage))
            {
                _logger.Warn($"执行失败 ({sw.ElapsedMilliseconds}ms, exit={process.ExitCode}): {commandSummary} -> {errorMessage}");
            }

            return new CliResult<DaemonResponse>
            {
                Success = ok,
                ExitCode = process.ExitCode,
                StdOut = stdout,
                StdErr = stderr,
                Data = parsed,
                ErrorMessage = errorMessage
            };
        }
        catch (OperationCanceledException)
        {
            _logger.Warn($"命令被取消: {commandSummary}");
            throw;
        }
        catch (Exception ex)
        {
            _logger.Error($"执行命令异常: {commandSummary}", ex);
            return new CliResult<DaemonResponse>
            {
                Success = false,
                ExitCode = -1,
                ErrorMessage = ex.Message
            };
        }
    }

    private static bool IsExpectedStoppedDaemonProbe(IReadOnlyList<string> args, string? errorMessage)
    {
        return args.Count >= 2
            && args[0] == "ctl"
            && args[1] == "status"
            && !string.IsNullOrWhiteSpace(errorMessage);
    }

    public void Dispose()
    {
        _daemonLock.Dispose();
    }
}

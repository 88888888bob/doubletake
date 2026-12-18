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
    private bool _disposed;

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
        await _daemonLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!File.Exists(exePath))
            {
                var msg = $"未找到 doubletake.exe: {exePath}";
                _logger.Warn(msg);
                return new CliResult<DaemonResponse> { Success = false, ExitCode = -1, ErrorMessage = msg };
            }

            var probe = await GetStatusAsync(exePath, ct).ConfigureAwait(false);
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

                lastResult = await GetStatusAsync(exePath, ct).ConfigureAwait(false);
                if (lastResult.Success && lastResult.Data is { Ok: true })
                {
                    _logger.Info($"daemon 就绪: pid={process.Id}, state={lastResult.Data.State}");
                    return lastResult;
                }

                await Task.Delay(250, ct).ConfigureAwait(false);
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

    public Task<CliResult<DaemonResponse>> ShutdownDaemonAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "shutdown"], logSuccess: true, ct: ct);

    public async Task StopOwnedDaemonAsync(string exePath)
    {
        if (_disposed)
        {
            return;
        }

        await _daemonLock.WaitAsync().ConfigureAwait(false);
        try
        {
            var process = _ownedDaemonProcess;
            _ownedDaemonProcess = null;

            if (process is null)
            {
                return;
            }

            _logger.Info($"正在停止由 GUI 启动的 daemon: pid={process.Id}");
            await StopOwnedProcessInternalAsync(exePath, process, CancellationToken.None).ConfigureAwait(false);
            process.Dispose();
        }
        finally
        {
            _daemonLock.Release();
        }
    }

    public async Task<CliResult<DaemonResponse>> StopDaemonAsync(
        string exePath,
        bool allowExternalProcessKill = true,
        CancellationToken ct = default)
    {
        await _daemonLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var owned = _ownedDaemonProcess;
            if (owned is not null)
            {
                _ownedDaemonProcess = null;
                var stopped = await StopOwnedProcessInternalAsync(exePath, owned, ct).ConfigureAwait(false);
                owned.Dispose();
                return stopped
                    ? new CliResult<DaemonResponse> { Success = true, ExitCode = 0 }
                    : new CliResult<DaemonResponse>
                    {
                        Success = false,
                        ExitCode = -1,
                        ErrorMessage = "无法停止由本 GUI 启动的 doubletake daemon"
                    };
            }

            if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath))
            {
                return new CliResult<DaemonResponse>
                {
                    Success = false,
                    ExitCode = -1,
                    ErrorMessage = $"未找到 doubletake.exe: {exePath}"
                };
            }

            _logger.Info("尝试通过 ctl shutdown 优雅结束运行中的 doubletake daemon...");
            var shutdownResult = await ShutdownDaemonAsync(exePath, ct).ConfigureAwait(false);
            if (shutdownResult.Success)
            {
                if (await WaitForDaemonStoppedAsync(exePath, TimeSpan.FromSeconds(3), ct).ConfigureAwait(false))
                {
                    _logger.Info("已通过 ctl shutdown 成功结束 doubletake daemon。");
                    return shutdownResult;
                }
                _logger.Warn("ctl shutdown 已返回成功，但 daemon 控制端仍在响应，准备进一步清理。");
            }
            else
            {
                _logger.Warn($"ctl shutdown 未能停止 daemon: {shutdownResult.ErrorMessage}");
            }

            if (!allowExternalProcessKill)
            {
                return shutdownResult;
            }

            try
            {
                await DisconnectAsync(exePath, null, ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.Warn($"终止外部 daemon 前断开投屏失败: {ex.Message}");
            }

            var killedCount = TerminateMatchingDaemonProcesses(exePath);
            if (await WaitForDaemonStoppedAsync(exePath, TimeSpan.FromSeconds(3), ct).ConfigureAwait(false))
            {
                _logger.Info($"已结束外部 doubletake daemon（终止匹配进程数: {killedCount}）。");
                return new CliResult<DaemonResponse> { Success = true, ExitCode = 0 };
            }

            var finalProbe = await GetStatusAsync(exePath, ct).ConfigureAwait(false);
            if (!finalProbe.Success)
            {
                return new CliResult<DaemonResponse> { Success = true, ExitCode = 0 };
            }

            return new CliResult<DaemonResponse>
            {
                Success = false,
                ExitCode = -1,
                ErrorMessage = "无法停止运行中的 doubletake daemon（可能权限不足或存在多路径实例），请通过命令行或任务管理器结束。"
            };
        }
        finally
        {
            _daemonLock.Release();
        }
    }

    private async Task<bool> StopOwnedProcessInternalAsync(string exePath, Process process, CancellationToken ct)
    {
        if (process.HasExited)
        {
            return true;
        }

        if (!string.IsNullOrWhiteSpace(exePath) && File.Exists(exePath))
        {
            var shutdownResult = await ShutdownDaemonAsync(exePath, ct).ConfigureAwait(false);
            if (shutdownResult.Success)
            {
                using var waitCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                waitCts.CancelAfter(TimeSpan.FromSeconds(3));
                try
                {
                    await process.WaitForExitAsync(waitCts.Token).ConfigureAwait(false);
                    _logger.Info($"由 GUI 启动的 daemon 已优雅退出: pid={process.Id}");
                    return true;
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    _logger.Warn($"等待 daemon 优雅退出超时，准备强制终止: pid={process.Id}");
                }
            }

            try
            {
                await DisconnectAsync(exePath, null, CancellationToken.None).ConfigureAwait(false);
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
                await process.WaitForExitAsync(CancellationToken.None).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.Error($"终止 daemon 进程失败: pid={process.Id}", ex);
                return false;
            }
        }

        return true;
    }

    private async Task<bool> WaitForDaemonStoppedAsync(string exePath, TimeSpan timeout, CancellationToken ct)
    {
        var deadline = DateTime.UtcNow + timeout;
        while (DateTime.UtcNow < deadline)
        {
            ct.ThrowIfCancellationRequested();
            var probe = await GetStatusAsync(exePath, ct).ConfigureAwait(false);
            if (!probe.Success)
            {
                return true;
            }
            await Task.Delay(200, ct).ConfigureAwait(false);
        }
        return false;
    }

    private int TerminateMatchingDaemonProcesses(string exePath)
    {
        var killed = 0;
        var expectedFullPath = Path.GetFullPath(exePath);
        var processName = Path.GetFileNameWithoutExtension(exePath);

        foreach (var proc in Process.GetProcessesByName(processName))
        {
            using (proc)
            {
                if (proc.Id == Environment.ProcessId)
                {
                    continue;
                }

                string? modulePath = null;
                try
                {
                    modulePath = proc.MainModule?.FileName;
                }
                catch (Exception ex)
                {
                    _logger.Warn($"无法读取进程路径 (pid={proc.Id}): {ex.Message}");
                    continue;
                }

                if (string.IsNullOrWhiteSpace(modulePath) ||
                    !string.Equals(Path.GetFullPath(modulePath), expectedFullPath, StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                try
                {
                    _logger.Info($"正在结束外部 doubletake 进程: pid={proc.Id}, path={modulePath}");
                    proc.Kill(entireProcessTree: true);
                    proc.WaitForExit(3000);
                    killed++;
                }
                catch (Exception ex)
                {
                    _logger.Error($"结束外部 doubletake 进程失败: pid={proc.Id}", ex);
                }
            }
        }

        return killed;
    }

    public Task<CliResult<DaemonResponse>> GetStatusAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "status"], logSuccess: false, ct: ct);

    public Task<CliResult<DaemonResponse>> DiscoverAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "discover"], logSuccess: true, ct: ct);

    public Task<CliResult<DaemonResponse>> GetDevicesAsync(string exePath, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "devices"], logSuccess: false, ct: ct);

    public Task<CliResult<DaemonResponse>> GetDisplaysAsync(string exePath, bool logSuccess = true, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "displays"], logSuccess: logSuccess, ct: ct);

    public Task<CliResult<DaemonResponse>> GetCamerasAsync(string exePath, bool logSuccess = true, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "cameras"], logSuccess: logSuccess, ct: ct);

    public Task<CliResult<DaemonResponse>> GetMicsAsync(string exePath, bool logSuccess = true, CancellationToken ct = default)
        => RunCtlAsync(exePath, ["ctl", "mics"], logSuccess: logSuccess, ct: ct);

    public Task<CliResult<DaemonResponse>> ConnectAsync(
        string exePath,
        string target,
        string? displaySelector,
        string? deviceId,
        string? pin,
        string? cameraSelector = null,
        string? audioSource = null,
        string? micSelector = null,
        bool? noAudio = null,
        CancellationToken ct = default)
    {
        var args = new List<string> { "ctl", "connect" };
        if (!string.IsNullOrWhiteSpace(cameraSelector))
        {
            args.Add("-camera");
            args.Add(cameraSelector);
        }
        else if (!string.IsNullOrWhiteSpace(displaySelector))
        {
            args.Add("-display");
            args.Add(displaySelector);
        }
        if (noAudio == true)
        {
            args.Add("-no-audio");
        }
        else
        {
            if (noAudio == false)
            {
                args.Add("-no-audio=false");
            }
            if (!string.IsNullOrWhiteSpace(audioSource))
            {
                args.Add("-audio-source");
                args.Add(audioSource);
            }
            if (!string.IsNullOrWhiteSpace(micSelector))
            {
                args.Add("-mic");
                args.Add(micSelector);
            }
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
            await process.WaitForExitAsync(ct).ConfigureAwait(false);

            var stdout = (await stdoutTask.ConfigureAwait(false)).Trim();
            var stderr = (await stderrTask.ConfigureAwait(false)).Trim();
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
        if (_disposed)
        {
            return;
        }
        _disposed = true;
        _daemonLock.Dispose();
    }
}

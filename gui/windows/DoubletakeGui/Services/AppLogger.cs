using System.Collections.Concurrent;
using System.Collections.ObjectModel;
using System.IO;
using System.Text;
using System.Windows;
using System.Windows.Threading;

namespace DoubletakeGui.Services;

/// <summary>
/// 线程安全的标准日志记录器：同时写入本地日志文件与 UI 日志集合。
/// </summary>
public sealed class AppLogger
{
    private const int MaxUiLogEntries = 500;
    private readonly object _fileLock = new();
    private readonly Dispatcher? _uiDispatcher;
    private readonly ConcurrentQueue<string> _pendingUiEntries = new();
    private int _uiFlushScheduled;
    private int _clearPending;

    public string LogDirectory { get; }
    public string LogFilePath { get; }
    public ObservableCollection<string> Entries { get; } = [];

    public AppLogger(Dispatcher? uiDispatcher = null)
    {
        _uiDispatcher = uiDispatcher ?? Application.Current?.Dispatcher;
        (LogDirectory, LogFilePath, var fallbackReason) = ResolveWritableLogLocation();
        if (!string.IsNullOrWhiteSpace(fallbackReason))
        {
            Warn($"程序目录日志不可写，已降级到用户本地目录: {LogFilePath} ({fallbackReason})");
        }
    }

    private static (string DirectoryPath, string FilePath, string? FallbackReason) ResolveWritableLogLocation()
    {
        var processDir = Path.GetDirectoryName(Environment.ProcessPath);
        var appDir = string.IsNullOrWhiteSpace(processDir) ? AppContext.BaseDirectory : processDir;
        var preferredDir = Path.Combine(appDir, "logs");
        var preferredFile = Path.Combine(preferredDir, "gui.log");

        try
        {
            EnsureWritableFile(preferredDir, preferredFile);
            return (preferredDir, preferredFile, null);
        }
        catch (Exception ex)
        {
            var fallbackDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "doubletake-gui",
                "logs");
            var fallbackFile = Path.Combine(fallbackDir, "gui.log");
            try
            {
                EnsureWritableFile(fallbackDir, fallbackFile);
            }
            catch
            {
                // 即使兜底目录也不可写，仍保留路径避免初始化崩溃
            }
            return (fallbackDir, fallbackFile, $"{ex.GetType().Name}: {ex.Message}");
        }
    }

    private static void EnsureWritableFile(string dir, string filePath)
    {
        Directory.CreateDirectory(dir);
        using var stream = new FileStream(filePath, FileMode.Append, FileAccess.Write, FileShare.ReadWrite);
    }

    public void Info(string message) => Write("INFO", message, null);

    public void Warn(string message) => Write("WARN", message, null);

    public void Error(string message, Exception? ex = null) => Write("ERROR", message, ex);

    public void ClearUiEntries()
    {
        while (_pendingUiEntries.TryDequeue(out _))
        {
        }

        if (_uiDispatcher is not null && !_uiDispatcher.CheckAccess())
        {
            Interlocked.Exchange(ref _clearPending, 1);
            ScheduleUiFlush();
            return;
        }

        Interlocked.Exchange(ref _clearPending, 0);
        Entries.Clear();
        Info("日志视图已清空");
    }

    private void Write(string level, string message, Exception? ex)
    {
        var timestamp = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff");
        var sb = new StringBuilder();
        sb.Append('[').Append(timestamp).Append("] [").Append(level).Append("] ").Append(message);
        if (ex is not null)
        {
            sb.AppendLine();
            sb.Append("  Exception: ").Append(ex.GetType().FullName).Append(": ").Append(ex.Message);
            if (!string.IsNullOrWhiteSpace(ex.StackTrace))
            {
                sb.AppendLine();
                sb.Append(ex.StackTrace);
            }
            if (ex.InnerException is not null)
            {
                sb.AppendLine();
                sb.Append("  InnerException: ").Append(ex.InnerException.GetType().FullName)
                    .Append(": ").Append(ex.InnerException.Message);
                if (!string.IsNullOrWhiteSpace(ex.InnerException.StackTrace))
                {
                    sb.AppendLine();
                    sb.Append(ex.InnerException.StackTrace);
                }
            }
        }

        var line = sb.ToString();
        lock (_fileLock)
        {
            try
            {
                File.AppendAllText(LogFilePath, line + Environment.NewLine, Encoding.UTF8);
            }
            catch
            {
                // 日志落盘失败不应导致主程序崩溃
            }
        }

        AppendUiEntry(line);
    }

    private void AppendUiEntry(string line)
    {
        if (_uiDispatcher is null || _uiDispatcher.HasShutdownStarted || _uiDispatcher.HasShutdownFinished)
        {
            return;
        }

        _pendingUiEntries.Enqueue(line);
        ScheduleUiFlush();
    }

    private void ScheduleUiFlush()
    {
        if (_uiDispatcher is null || _uiDispatcher.HasShutdownStarted || _uiDispatcher.HasShutdownFinished)
        {
            return;
        }

        if (Interlocked.CompareExchange(ref _uiFlushScheduled, 1, 0) != 0)
        {
            return;
        }

        try
        {
            // 以 Background 优先级批量刷新日志，避免高频日志抢占预览帧 Render 优先级
            _uiDispatcher.BeginInvoke(DispatcherPriority.Background, new Action(FlushUiEntries));
        }
        catch
        {
            Interlocked.Exchange(ref _uiFlushScheduled, 0);
        }
    }

    private void FlushUiEntries()
    {
        try
        {
            if (Interlocked.Exchange(ref _clearPending, 0) == 1)
            {
                Entries.Clear();
            }

            var batch = new List<string>();
            while (_pendingUiEntries.TryDequeue(out var entry))
            {
                batch.Add(entry);
            }

            if (batch.Count == 0)
            {
                return;
            }

            var startIndex = batch.Count > MaxUiLogEntries ? batch.Count - MaxUiLogEntries : 0;
            var addCount = batch.Count - startIndex;
            var overflow = Entries.Count + addCount - MaxUiLogEntries;
            for (var i = 0; i < overflow && Entries.Count > 0; i++)
            {
                Entries.RemoveAt(0);
            }

            for (var i = startIndex; i < batch.Count; i++)
            {
                Entries.Add(batch[i]);
            }
        }
        finally
        {
            Interlocked.Exchange(ref _uiFlushScheduled, 0);
            if (!_pendingUiEntries.IsEmpty || Volatile.Read(ref _clearPending) == 1)
            {
                ScheduleUiFlush();
            }
        }
    }
}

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

    public string LogDirectory { get; }
    public string LogFilePath { get; }
    public ObservableCollection<string> Entries { get; } = [];

    public AppLogger(Dispatcher? uiDispatcher = null)
    {
        _uiDispatcher = uiDispatcher ?? Application.Current?.Dispatcher;
        LogDirectory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "doubletake-gui");
        Directory.CreateDirectory(LogDirectory);
        LogFilePath = Path.Combine(LogDirectory, "gui.log");
    }

    public void Info(string message) => Write("INFO", message, null);

    public void Warn(string message) => Write("WARN", message, null);

    public void Error(string message, Exception? ex = null) => Write("ERROR", message, ex);

    public void ClearUiEntries()
    {
        if (_uiDispatcher is not null && !_uiDispatcher.CheckAccess())
        {
            _uiDispatcher.BeginInvoke(ClearUiEntries);
            return;
        }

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
        if (_uiDispatcher is null)
        {
            return;
        }

        if (!_uiDispatcher.CheckAccess())
        {
            _uiDispatcher.BeginInvoke(() => AppendUiEntry(line));
            return;
        }

        Entries.Add(line);
        while (Entries.Count > MaxUiLogEntries)
        {
            Entries.RemoveAt(0);
        }
    }
}

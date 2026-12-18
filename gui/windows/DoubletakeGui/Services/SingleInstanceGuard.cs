using System.Diagnostics;
using System.Runtime.InteropServices;

namespace DoubletakeGui.Services;

/// <summary>
/// 通过命名互斥锁与事件句柄保证应用单实例运行，并在重复启动时唤醒已有主窗口。
/// </summary>
public sealed class SingleInstanceGuard : IDisposable
{
    private const string MutexName = @"Local\DoubletakeGui_SingleInstance_Mutex";
    private const string ActivateEventName = @"Local\DoubletakeGui_Activate_Event";
    private const int SwShow = 5;
    private const int SwRestore = 9;

    private readonly Mutex _mutex;
    private readonly bool _ownsMutex;
    private readonly CancellationTokenSource _cts = new();
    private EventWaitHandle? _activateEvent;
    private Thread? _listenerThread;
    private bool _disposed;

    public bool IsFirstInstance => _ownsMutex;

    public SingleInstanceGuard()
    {
        _mutex = new Mutex(initiallyOwned: true, MutexName, out var createdNew);
        if (createdNew)
        {
            _ownsMutex = true;
            return;
        }

        // 若前一个进程异常崩溃遗留 Abandoned Mutex，非阻塞尝试接管以避免永久无法启动。
        try
        {
            _ownsMutex = _mutex.WaitOne(0, exitContext: false);
        }
        catch (AbandonedMutexException)
        {
            _ownsMutex = true;
        }
    }

    public void StartListening(Action onActivateRequested)
    {
        if (!_ownsMutex || _disposed || _listenerThread is not null)
        {
            return;
        }

        _activateEvent = new EventWaitHandle(
            initialState: false,
            mode: EventResetMode.AutoReset,
            name: ActivateEventName);

        _listenerThread = new Thread(() =>
        {
            var handles = new WaitHandle[] { _activateEvent, _cts.Token.WaitHandle };
            while (!_cts.IsCancellationRequested)
            {
                try
                {
                    var signaled = WaitHandle.WaitAny(handles);
                    if (signaled == 0 && !_cts.IsCancellationRequested)
                    {
                        onActivateRequested();
                    }
                    else
                    {
                        break;
                    }
                }
                catch (ObjectDisposedException)
                {
                    break;
                }
            }
        })
        {
            IsBackground = true,
            Name = "DoubletakeGui.SingleInstanceListener"
        };
        _listenerThread.Start();
    }

    public static bool NotifyExistingInstance()
    {
        try
        {
            using var existingEvent = EventWaitHandle.OpenExisting(ActivateEventName);
            existingEvent.Set();
            return true;
        }
        catch (WaitHandleCannotBeOpenedException)
        {
            // 事件尚未就绪时，兜底通过进程主窗口句柄唤醒。
        }
        catch
        {
            // 忽略后走进程兜底
        }

        try
        {
            using var current = Process.GetCurrentProcess();
            foreach (var proc in Process.GetProcessesByName(current.ProcessName))
            {
                using (proc)
                {
                    if (proc.Id == current.Id)
                    {
                        continue;
                    }

                    var hwnd = proc.MainWindowHandle;
                    if (hwnd != IntPtr.Zero)
                    {
                        BringWindowToFront(hwnd, isMinimized: true);
                        return true;
                    }
                }
            }
        }
        catch
        {
            // 忽略兜底查找失败
        }

        return false;
    }

    public static void BringWindowToFront(IntPtr hwnd, bool isMinimized)
    {
        if (hwnd == IntPtr.Zero)
        {
            return;
        }

        ShowWindow(hwnd, isMinimized ? SwRestore : SwShow);
        SetForegroundWindow(hwnd);
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }
        _disposed = true;

        _cts.Cancel();
        _activateEvent?.Dispose();
        _cts.Dispose();

        if (_ownsMutex)
        {
            try
            {
                _mutex.ReleaseMutex();
            }
            catch (ApplicationException)
            {
                // 若当前线程不再持有互斥锁，安全忽略。
            }
            catch (ObjectDisposedException)
            {
                // 互斥锁已释放，安全忽略。
            }
        }
        _mutex.Dispose();
    }
}

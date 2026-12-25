using System.Collections.Specialized;
using System.ComponentModel;
using System.Threading;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Threading;
using DoubletakeGui.Models;
using DoubletakeGui.Services;
using DoubletakeGui.ViewModels;
using DoubletakeGui.Views;
using Microsoft.Win32;

namespace DoubletakeGui;

public partial class MainWindow : Window
{
    private readonly MainViewModel _viewModel;
    private int _logScrollPending;

    public MainWindow(MainViewModel viewModel)
    {
        InitializeComponent();
        _viewModel = viewModel;
        DataContext = _viewModel;

        _viewModel.BrowseExeRequested += OnBrowseExeRequested;
        _viewModel.CredentialRequested += OnCredentialRequested;
        _viewModel.RenameDeviceRequested += OnRenameDeviceRequested;
        _viewModel.LogEntries.CollectionChanged += OnLogEntriesChanged;

        Loaded += async (_, _) =>
        {
            SystemEvents.DisplaySettingsChanged += OnDisplaySettingsChanged;
            await _viewModel.InitializeAsync();
        };
        StateChanged += (_, _) => _viewModel.SetWindowMinimized(WindowState == WindowState.Minimized);
        Closed += (_, _) =>
        {
            SystemEvents.DisplaySettingsChanged -= OnDisplaySettingsChanged;
            _viewModel.LogEntries.CollectionChanged -= OnLogEntriesChanged;
            _viewModel.SetWindowMinimized(true);
        };
    }

    public void BringToFront()
    {
        if (!IsVisible)
        {
            Show();
        }

        var wasMinimized = WindowState == WindowState.Minimized;
        if (wasMinimized)
        {
            WindowState = WindowState.Normal;
        }

        var hwnd = new WindowInteropHelper(this).Handle;
        SingleInstanceGuard.BringWindowToFront(hwnd, wasMinimized);

        Activate();
        Topmost = true;
        Topmost = false;
        Focus();
    }

    private void OnDisplaySettingsChanged(object? sender, EventArgs e)
    {
        Dispatcher.BeginInvoke(async () => await _viewModel.OnSystemDisplaySettingsChangedAsync());
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        var prompt = _viewModel.Streams.Count > 0
            ? $"当前有 {_viewModel.Streams.Count} 路投屏会话正在运行，退出将断开所有连接。\n\n确定要退出 Doubletake 吗？"
            : "确定要退出 Doubletake 投屏控制台吗？";

        var result = MessageBox.Show(
            this,
            prompt,
            "确认退出",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question,
            MessageBoxResult.No);

        if (result != MessageBoxResult.Yes)
        {
            e.Cancel = true;
            return;
        }

        base.OnClosing(e);
    }

    private string? OnBrowseExeRequested()
    {
        var dialog = new OpenFileDialog
        {
            Title = "选择 doubletake.exe",
            Filter = "Doubletake 可执行文件 (doubletake.exe)|doubletake.exe|可执行文件 (*.exe)|*.exe",
            CheckFileExists = true
        };
        return dialog.ShowDialog(this) == true ? dialog.FileName : null;
    }

    private Task<string?> OnCredentialRequested(CredentialPromptRequest request)
    {
        Activate();
        var dialog = new PinDialog(request)
        {
            Owner = this
        };
        var confirmed = dialog.ShowDialog() == true;
        return Task.FromResult(confirmed ? dialog.SecretValue : null);
    }

    private string? OnRenameDeviceRequested(DeviceInfo device)
    {
        var dialog = new RenameDeviceDialog(device)
        {
            Owner = this
        };
        return dialog.ShowDialog() == true ? dialog.AliasResult : null;
    }

    private void OnLogEntriesChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (e.Action != NotifyCollectionChangedAction.Add || !LogExpander.IsExpanded || LogTextBox.SelectionLength != 0)
        {
            return;
        }

        if (Interlocked.CompareExchange(ref _logScrollPending, 1, 0) != 0)
        {
            return;
        }

        Dispatcher.BeginInvoke(DispatcherPriority.Background, new Action(() =>
        {
            try
            {
                if (LogExpander.IsExpanded && LogTextBox.SelectionLength == 0)
                {
                    LogTextBox.ScrollToEnd();
                }
            }
            finally
            {
                Interlocked.Exchange(ref _logScrollPending, 0);
            }
        }));
    }
}

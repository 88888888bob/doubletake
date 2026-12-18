using System.Windows;
using System.Windows.Threading;
using DoubletakeGui.Services;
using DoubletakeGui.ViewModels;

namespace DoubletakeGui;

public partial class App : Application
{
    private SingleInstanceGuard? _singleInstance;
    private AppLogger? _logger;
    private DoubletakeCliService? _cli;
    private MainViewModel? _viewModel;
    private volatile bool _isExiting;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _singleInstance = new SingleInstanceGuard();
        if (!_singleInstance.IsFirstInstance)
        {
            SingleInstanceGuard.NotifyExistingInstance();
            _singleInstance.Dispose();
            _singleInstance = null;
            Shutdown(0);
            return;
        }

        _logger = new AppLogger(Dispatcher);
        RegisterGlobalExceptionHandlers();
        _logger.Info($"Doubletake GUI 启动: args={string.Join(' ', e.Args)}, logFile={_logger.LogFilePath}");

        var settingsStore = new SettingsStore(_logger);
        _cli = new DoubletakeCliService(_logger);
        _viewModel = new MainViewModel(_logger, settingsStore, _cli);

        var window = new MainWindow(_viewModel);
        MainWindow = window;
        _singleInstance.StartListening(() =>
        {
            if (_isExiting)
            {
                return;
            }

            Dispatcher.BeginInvoke(() =>
            {
                if (_isExiting)
                {
                    return;
                }
                _logger?.Info("检测到重复启动请求，已激活并显示当前主窗口。");
                window.BringToFront();
            });
        });
        window.Show();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _isExiting = true;

        try
        {
            // 先释放单实例锁，确保关闭后立即允许再次打开新实例。
            _singleInstance?.Dispose();
            _singleInstance = null;

            if (_viewModel is not null)
            {
                _viewModel.PrepareForExit();
                var cleanupTask = Task.Run(() => _viewModel.CleanupBackgroundResourcesAsync());
                if (!cleanupTask.Wait(TimeSpan.FromSeconds(5)))
                {
                    _logger?.Warn("等待后台资源清理超时 (5s)，继续退出。");
                }
            }

            _logger?.Info($"Doubletake GUI 已退出: code={e.ApplicationExitCode}");
        }
        catch (Exception ex)
        {
            _logger?.Error("应用退出清理异常", ex);
        }
        finally
        {
            _cli?.Dispose();
            _singleInstance?.Dispose();
            _singleInstance = null;
        }

        base.OnExit(e);
    }

    private void RegisterGlobalExceptionHandlers()
    {
        DispatcherUnhandledException += OnDispatcherUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += OnDomainUnhandledException;
        TaskScheduler.UnobservedTaskException += OnUnobservedTaskException;
    }

    private void OnDispatcherUnhandledException(object sender, DispatcherUnhandledExceptionEventArgs e)
    {
        _logger?.Error("UI 线程未处理异常", e.Exception);
        MessageBox.Show(
            $"发生未处理异常：{e.Exception.Message}\n详细堆栈已记录到日志。",
            "Doubletake 错误",
            MessageBoxButton.OK,
            MessageBoxImage.Error);
        e.Handled = true;
    }

    private void OnDomainUnhandledException(object sender, UnhandledExceptionEventArgs e)
    {
        _logger?.Error("AppDomain 未处理异常", e.ExceptionObject as Exception);
    }

    private void OnUnobservedTaskException(object? sender, UnobservedTaskExceptionEventArgs e)
    {
        _logger?.Error("后台任务未观察异常", e.Exception);
        e.SetObserved();
    }
}

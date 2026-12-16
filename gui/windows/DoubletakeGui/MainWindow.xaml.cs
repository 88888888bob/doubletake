using System.Collections.Specialized;
using System.Windows;
using DoubletakeGui.ViewModels;
using DoubletakeGui.Views;
using Microsoft.Win32;

namespace DoubletakeGui;

public partial class MainWindow : Window
{
    private readonly MainViewModel _viewModel;

    public MainWindow(MainViewModel viewModel)
    {
        InitializeComponent();
        _viewModel = viewModel;
        DataContext = _viewModel;

        _viewModel.BrowseExeRequested += OnBrowseExeRequested;
        _viewModel.CredentialRequested += OnCredentialRequested;
        _viewModel.LogEntries.CollectionChanged += OnLogEntriesChanged;

        Loaded += async (_, _) => await _viewModel.InitializeAsync();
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
        var dialog = new PinDialog(request)
        {
            Owner = this
        };
        var confirmed = dialog.ShowDialog() == true;
        return Task.FromResult(confirmed ? dialog.SecretValue : null);
    }

    private void OnLogEntriesChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (e.Action == NotifyCollectionChangedAction.Add && LogListBox.Items.Count > 0)
        {
            LogListBox.ScrollIntoView(LogListBox.Items[^1]);
        }
    }
}

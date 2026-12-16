using System.Windows;
using DoubletakeGui.Models;

namespace DoubletakeGui.Views;

public partial class RenameDeviceDialog : Window
{
    public string? AliasResult { get; private set; }

    public RenameDeviceDialog(DeviceInfo device)
    {
        InitializeComponent();

        OriginalNameText.Text = $"原始设备名：{device.Name} ({device.Ip})";
        AliasBox.Text = string.IsNullOrWhiteSpace(device.CustomAlias) ? device.Name : device.CustomAlias;

        Loaded += (_, _) =>
        {
            AliasBox.Focus();
            AliasBox.SelectAll();
        };
    }

    private void OnConfirmClick(object sender, RoutedEventArgs e)
    {
        AliasResult = AliasBox.Text.Trim();
        DialogResult = true;
    }

    private void OnClearClick(object sender, RoutedEventArgs e)
    {
        AliasResult = string.Empty;
        DialogResult = true;
    }

    private void OnCancelClick(object sender, RoutedEventArgs e)
    {
        AliasResult = null;
        DialogResult = false;
    }
}

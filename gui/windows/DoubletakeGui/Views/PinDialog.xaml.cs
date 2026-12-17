using System.Windows;
using DoubletakeGui.ViewModels;

namespace DoubletakeGui.Views;

public partial class PinDialog : Window
{
    public string? SecretValue { get; private set; }

    public PinDialog(CredentialPromptRequest request)
    {
        InitializeComponent();

        var isPassword = string.Equals(request.CredentialKind, "password", StringComparison.OrdinalIgnoreCase);
        HeaderText.Text = isPassword ? "请输入接收端访问密码" : "请输入屏幕显示的 PIN 码";
        SubtitleText.Text = isPassword
            ? $"目标设备 {request.TargetLabel} ({request.TargetIp}) 需要访问密码才能继续投屏。"
            : $"请在 {request.TargetLabel} ({request.TargetIp}) 屏幕上查看配对 PIN 码并输入。";
        SecretPlaceholder.Text = isPassword ? "请输入接收端访问密码" : "请输入屏幕显示的配对 PIN";

        Loaded += (_, _) => SecretBox.Focus();
    }

    private void OnSecretPasswordChanged(object sender, RoutedEventArgs e)
    {
        SecretPlaceholder.Visibility = string.IsNullOrEmpty(SecretBox.Password)
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private void OnConfirmClick(object sender, RoutedEventArgs e)
    {
        SecretValue = SecretBox.Password;
        DialogResult = true;
    }

    private void OnCancelClick(object sender, RoutedEventArgs e)
    {
        SecretValue = null;
        DialogResult = false;
    }
}

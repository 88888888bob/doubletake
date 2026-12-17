using System.Windows;
using DoubletakeGui.ViewModels;

namespace DoubletakeGui.Views;

public partial class PinDialog : Window
{
    private readonly bool _isPassword;

    public string? SecretValue { get; private set; }

    public PinDialog(CredentialPromptRequest request)
    {
        InitializeComponent();

        _isPassword = string.Equals(request.CredentialKind, "password", StringComparison.OrdinalIgnoreCase);
        HeaderText.Text = _isPassword ? "请输入接收端访问密码" : "请输入屏幕显示的 PIN 码";
        SubtitleText.Text = _isPassword
            ? $"目标设备 {request.TargetLabel} ({request.TargetIp}) 需要访问密码才能继续投屏。"
            : $"请在 {request.TargetLabel} ({request.TargetIp}) 屏幕上查看配对 PIN 码并输入。";

        if (_isPassword)
        {
            PinBox.Visibility = Visibility.Collapsed;
            PasswordContainer.Visibility = Visibility.Visible;
            Loaded += (_, _) => SecretBox.Focus();
        }
        else
        {
            PinBox.Visibility = Visibility.Visible;
            PasswordContainer.Visibility = Visibility.Collapsed;
            Loaded += (_, _) => PinBox.Focus();
        }
    }

    private void OnSecretPasswordChanged(object sender, RoutedEventArgs e)
    {
        SecretPlaceholder.Visibility = string.IsNullOrEmpty(SecretBox.Password)
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private void OnConfirmClick(object sender, RoutedEventArgs e)
    {
        var value = _isPassword ? SecretBox.Password : PinBox.Text.Trim();
        if (string.IsNullOrWhiteSpace(value))
        {
            if (_isPassword)
            {
                SecretBox.Focus();
            }
            else
            {
                PinBox.Focus();
            }
            return;
        }

        SecretValue = value;
        DialogResult = true;
    }

    private void OnCancelClick(object sender, RoutedEventArgs e)
    {
        SecretValue = null;
        DialogResult = false;
    }
}

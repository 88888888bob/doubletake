# Doubletake Windows GUI (WPF / .NET 8)

本目录提供面向 Windows 的桌面 GUI 控制台，通过命令行启动 `doubletake.exe -daemonize` 并调用 `doubletake.exe ctl` JSON 接口完成显示器选择、局域网 AirPlay 设备发现、投屏连接、PIN/密码认证及音频控制。

## 环境要求

- Windows 10 / Windows 11
- [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)（或 Visual Studio 2022 17.8+）
- 已编译好的 Windows 版 `doubletake.exe`

## 构建与运行

```powershell
# 构建 Release 版本
dotnet build gui/windows/DoubletakeGui/DoubletakeGui.sln -c Release

# 直接运行 GUI
dotnet run --project gui/windows/DoubletakeGui/DoubletakeGui.csproj
```

程序启动后会自动查找当前目录、仓库 `bin/` 目录或 `PATH` 中的 `doubletake.exe`；也可在顶部栏手动浏览指定路径。运行日志与配置保存在 `%LocalAppData%\doubletake-gui\`。

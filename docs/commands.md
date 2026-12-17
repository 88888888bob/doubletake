# `doubletake` 命令目录

本文档整理 `doubletake` 主程序及其守护进程控制子命令 `doubletake ctl` 的全部参数、返回值格式与常用组合示例，适用于命令行操作与第三方 GUI 启动器集成。

---

## 概述

`doubletake` 支持三种运行形态：

1. **一次性查询命令**：快速枚举本机显示器（`-list-displays`）、摄像头（`-list-cameras`）、麦克风（`-list-mics`）或局域网 AirPlay 设备（`-list-devices`），支持 `-json` 机器可读输出。
2. **直连投屏模式**：`doubletake [flags]`，直接发现或连接指定 AirPlay 接收端并开始投屏。
3. **守护进程 + 控制模式**：先运行 `doubletake -daemonize`，再通过 `doubletake ctl <command>`（Unix Domain Socket + JSON）对多个接收端、多块显示器进行动态控制。

---

## 一、主命令参数（`doubletake [flags]`）

### 1.1 通用与信息查询

| 参数 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `-version` | `false` | 输出版本与提交信息后退出 |
| `-debug` | `false` | 开启详细调试日志（输出至标准错误 `stderr`） |
| `-list-displays` | `false` | 枚举当前活动显示器并退出（与 `-list-cameras` / `-list-mics` / `-list-devices` 互斥） |
| `-list-cameras` | `false` | 枚举当前本机可用摄像头（Windows 原生）并退出 |
| `-list-mics` | `false` | 枚举当前本机可用麦克风（Windows 原生）并退出 |
| `-list-devices` | `false` | 扫描局域网 AirPlay 接收端并退出 |
| `-discover-timeout` | `3s` | 配合 `-list-devices` 使用的 mDNS 扫描超时时间（必须为正数） |
| `-json` | `false` | 配合 `-list-displays`、`-list-cameras`、`-list-mics` 或 `-list-devices` 输出标准 JSON 数组到 `stdout` |

### 1.2 连接与认证

| 参数 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `-target` | 空 | 目标 AirPlay 接收端 IP 或主机名；留空时交互式搜索并选择设备 |
| `-port` | `7000` | 目标 AirPlay 服务端口 |
| `-code` | 空 | 接收端显示的配对 PIN 或配置的访问密码；**建议优先使用环境变量 `DOUBLETAKE_CODE`** |
| `-device-id` | 空 | 期望连接的接收端设备 ID（如来自设备发现结果）；若目标地址声明了不同设备 ID 将拒绝连接 |
| `-pair` | `false` | 即使本地已有凭据也强制重新配对（不能与 `-no-video` 组合用于纯音频设备） |
| `-creds` | `~/.config/doubletake/credentials.json` | 配对凭据与 Wayland restore token 保存路径（受 `XDG_CONFIG_HOME` 影响） |
| `-cred-backend` | `file` | 凭据存储后端：`file` 或 `keyring`（系统 Secret Service 密钥环） |

### 1.3 画面采集与编码

| 参数 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `-display` | 空（主屏） | 指定采集显示器，支持 `primary`、`secondary`、1-based 序号、平台 ID 或名称；不能与 `-camera` 或 `-video-source` 组合 |
| `-camera` | 空 | 指定本机摄像头采集（仅 Windows 原生）：支持 `default`、1-based 序号、ID 或名称；不能与 `-display`、`-no-video`、`-test`、`-video-source` 组合 |
| `-resolution` / `-s` | `max` | 目标编码画布：`max`（接收端可用的最高模式）或 `WIDTHxHEIGHT[@REFRESH]`（宽高 2–9999，刷新率 1–255） |
| `-fps` | `30` | 采集帧率；若 `-resolution` 带有 `@REFRESH` 则以其刷新率覆盖 |
| `-bitrate` | `0` | 视频码率（kbps）；`0` 表示自动与自适应码率控制 |
| `-hwaccel` | `auto` | 编码器选择：`auto`、`nvenc`、`vaapi`、`v4l2`、`openh264`、`none`（x264/x265；Windows/macOS 原生构建仅支持 `auto` 或 `none`） |
| `-video-codec` | `auto` | 视频编码格式：`auto`、`h264`、`hevc`（Windows 原生构建支持 `h264`） |
| `-no-cursor` | `false` | 不在采集视频中绘制鼠标指针 |
| `-no-video` | `false` | 仅传输音频到支持纯音频端点的接收端（不能与 `-no-audio`、`-video-source` 组合） |
| `-video-source` | 空 | 播放本地媒体文件、HTTP(S) URL 或 `-`（标准输入）；**需要包含 GStreamer 的构建**，不能与 `-daemonize`、`-no-video`、`-test`、`-display`、`-x11-window-*` 组合 |
| `-x11-window-id` | 空 | 仅 Linux X11：按窗口 XID（十进制或 `0x` 十六进制）采集单窗口 |
| `-x11-window-name` | 空 | 仅 Linux X11：按窗口标题采集单窗口（优先使用 `-x11-window-id`） |
| `-test` | `false` | 使用合成测试画面代替真实桌面采集，用于调试 |

### 1.4 音频与同步

| 参数 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `-audio-source` | `monitor` | 音频来源：`monitor`（复制默认输出设备音频）、`output`（仅 Linux GStreamer 独立输出设备）或 `mic`（Windows 原生麦克风） |
| `-mic` | 空 | 指定采集麦克风（Windows 原生，自动隐含 `-audio-source mic`）：`default`、1-based 序号、ID 或名称；不能与 `-no-audio` 组合 |
| `-no-audio` | `false` | 禁用音频流，仅投送画面（不能与 `-no-video` 组合） |
| `-target-latency-ms` | `0` | 音画联合播放延迟（毫秒）；`0` 表示按连接场景自动选择（Daemon 镜像 250 ms，直连纯音频 2 s） |

### 1.5 网络与守护进程

| 参数 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `-port-range` | 空 | 本地定时/音频 UDP 端口范围，格式 `MIN-MAX`（至少需 3 个连续端口，如 `60000-60010`）；留空由系统自动分配 |
| `-daemonize` | `false` | 以守护进程模式运行并监听控制 Socket |
| `-socket` | `$XDG_RUNTIME_DIR/doubletake.sock`（回退系统临时目录） | 守护进程控制 Socket 路径 |

---

## 二、`-display` 选择器规则与 JSON 输出格式

### 2.1 选择器匹配优先级

传入 `-display <selector>`（或 `doubletake ctl connect -display <selector>`）时，按以下顺序解析：

1. **空字符串或 `primary`**（忽略大小写）：选择主显示器。
2. **`secondary`**（忽略大小写）：选择第一块非主显示器；若当前仅有一块显示器则直接报错。
3. **平台唯一 `id`**（忽略大小写精确匹配）：例如 Windows 的 `\\.\DISPLAY2`、macOS 的 `CGDirectDisplayID` 数字、Linux X11 的 `HDMI-1`。
4. **1-based `index`**：例如 `1`、`2`（枚举时始终将主屏排在 `index: 1`）。
5. **可读名称 `name`**（忽略大小写精确匹配）。

> 说明：Linux Wayland 下由系统 `xdg-desktop-portal` 弹窗交互选屏，命令行传入的 `-display` 会记录提示日志并交由 portal 处理。

### 2.2 `-list-displays -json` 输出示例

```json
[
  {
    "index": 1,
    "id": "\\\\.\\DISPLAY1",
    "name": "Generic PnP Monitor",
    "primary": true,
    "x": 0,
    "y": 0,
    "width": 1920,
    "height": 1080
  },
  {
    "index": 2,
    "id": "\\\\.\\DISPLAY2",
    "name": "Virtual Display Driver",
    "primary": false,
    "x": 1920,
    "y": 0,
    "width": 1920,
    "height": 1080
  }
]
```

### 2.3 `-list-devices -json` 输出示例

```json
[
  {
    "name": "Living Room Apple TV",
    "model": "AppleTV14,1",
    "ip": "192.168.1.77",
    "port": 7000,
    "device_id": "AA:BB:CC:DD:EE:FF"
  }
]
```

---

## 三、守护进程控制命令（`doubletake ctl`）

所有 `doubletake ctl` 命令均向守护进程发送 JSON 请求，并在 `stdout` 输出格式化 JSON 响应；`ok == true` 时退出码为 `0`，失败时为 `1`（参数解析错误为 `2`）。

### 3.1 全局选项

```sh
doubletake ctl [-socket path] [-version] [-help|-h] <command> [args]
```

| 选项 | 说明 |
| :--- | :--- |
| `-socket path` | 指定守护进程 Socket 路径（需放在子命令之前） |
| `-version` | 输出 `doubletake ctl` 版本后退出 |
| `-help` / `-h` | 输出命令行帮助 |

### 3.2 子命令一览

| 命令 | 语法 | 说明 |
| :--- | :--- | :--- |
| `status` | `doubletake ctl status` | 返回守护进程整体状态、编码器数量及 `streams` 列表（每路含 `device`、`device_ip`、`state`、`display`、音视频延迟与码率等信息） |
| `discover` | `doubletake ctl discover` | 触发或获取当前发现的 AirPlay 设备列表 |
| `devices` | `doubletake ctl devices` | 返回守护进程已缓存的设备列表（不阻塞重新扫描） |
| `displays` | `doubletake ctl displays` | 返回宿主机的活动显示器列表（`displays`）与 Daemon 默认显示器（`display`） |
| `cameras` | `doubletake ctl cameras` | 返回宿主机的活动摄像头列表（`cameras`）与 Daemon 默认摄像头（`camera`） |
| `mics` | `doubletake ctl mics` | 返回宿主机的活动麦克风列表（`microphones`）、默认音频源（`audio_source`）与默认麦克风（`mic`） |
| `connect` | `doubletake ctl connect [-display sel \| -camera sel] [-audio-source src] [-mic sel] [-no-audio] [-device-id id] [target] [PIN]` | 向指定 `target`（或首个空闲已发现设备）开始投屏；支持按单路连接切换屏幕/摄像头及系统声音/麦克风/禁用音频 |
| `play` | `doubletake ctl play SOURCE [target]` | 将本地媒体文件或 HTTP(S) URL 投送到指定设备（需 GStreamer 构建；不支持与 `-display` 组合） |
| `pin` | `doubletake ctl pin <PIN-or-password>` | 为唯一正在等待认证的设备提交 PIN 码或访问密码（多设备同时等待时改用 `connect <target> <PIN>`） |
| `disconnect` | `doubletake ctl disconnect [target]` | 断开所有投屏会话，或仅断开指定 `target` IP 的会话 |
| `mute` | `doubletake ctl mute [target]` | 静音全部活动会话或指定 `target` IP 的接收端音频 |
| `unmute` | `doubletake ctl unmute [target]` | 取消全部活动会话或指定 `target` IP 的接收端静音 |
| `volume` | `doubletake ctl volume TARGET [DB]` | 查询或设置指定 `TARGET` 接收端的音量（单位 dB） |
| `shutdown` | `doubletake ctl shutdown`（别名 `stop`） | 断开全部活动会话并优雅停止正在运行的守护进程 |

> 注意：`connect` 的 `-display`、`-camera`、`-audio-source`、`-mic`、`-no-audio` 和 `-device-id` 属于子命令选项，需写在位置参数 `[target]` 之前，例如：
> `doubletake ctl connect -camera default -mic default 192.168.1.77`

---

## 四、环境变量

| 变量名 | 说明 |
| :--- | :--- |
| `DOUBLETAKE_CODE` | 接收端配对 PIN 或访问密码；优先级高于 `-code`，可避免密码留在命令行历史或进程列表中 |

---

## 五、常用场景示例

### 5.1 直连模式：PPT 演讲者模式（搭配 Windows Virtual Display Driver）

```powershell
# 1. 在系统中启用 Virtual Display Driver 虚拟副屏后，确认副屏已被识别
.\doubletake.exe -list-displays -json

# 2. 扫描局域网接收端
.\doubletake.exe -list-devices -discover-timeout 3s -json

# 3. 将虚拟副屏直接投屏到目标设备（主屏留给 PPT 演讲者视图）
.\doubletake.exe -display secondary -target 192.168.1.77
```

### 5.2 Daemon 模式：供 GUI 启动器调度

```powershell
# 1. 启动守护进程（可指定默认参数，也可以后续按连接覆盖 -display）
.\doubletake.exe -daemonize

# 2. GUI 获取设备列表与显示器列表
.\doubletake.exe ctl devices
.\doubletake.exe ctl displays

# 3. 发起指定副屏投屏，并在状态中查看当前流使用的 display
.\doubletake.exe ctl connect -display secondary 192.168.1.77
.\doubletake.exe ctl status

# 4. 演讲结束后断开（随后 GUI 可调用虚拟屏工具禁用副屏）
.\doubletake.exe ctl disconnect 192.168.1.77
```

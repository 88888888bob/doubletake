# AGENTS.md

本文件规定 `doubletake` 仓库的开发与协作规则。

## 分支与 Git 规则

- **严禁直接在 `main` 分支开发或提交**：`main` 必须始终保持干净，仅用于合入已验证的变更或发布标签。
- **在独立分支开发**：所有代码与文档修改均在 `dev` 或对应特性分支（如 `feat/*`、`fix/*`）上进行。
- **保持工作区整洁**：提交前清理临时文件与构建产物（可使用 `make clean`），不得提交二进制文件或个人凭证。

## 项目结构

- `cmd/doubletake/`：主 CLI 入口、参数解析与设备搜索。
- `cmd/doubletake-test-receiver/`：开发者专用诊断/测试 AirPlay 接收端，不包含在默认构建、安装与发布产物中。
- `internal/airplay/`：AirPlay / RAOP 协议核心（mDNS 发现、配对与 FairPlay 加密、PTP 时钟同步、音视频采集与 AAC-ELD/ALAC/H.264/HEVC 编码、跨平台原生采集 C/ObjC 桥接及测试接收端实现）。
- `internal/daemon/`：守护进程、多目标投屏管理与控制器（含 `daemoncli/`、`daemonclient/`）。
- `internal/version/`：构建版本与提交信息注入。
- `plasmoid/`、`docs/`、`scripts/`、`systemd/`、`completions/`、`man/`：KDE Plasma 小组件、开发/兼容文档、打包测试脚本、systemd 服务、Bash 补全及手册页。

## 开发与代码规范

- **简洁精准**：遵循极简高内聚原则，复用已有模块与辅助函数，避免重复逻辑与无端猜测需求；存在歧义时先向用户确认。
- **标准日志**：核心流程、关键参数以及错误/异常上下文必须记录清晰的标准日志，便于排查协议、采集与同步问题。
- **跨平台与 Build Tags**：修改 `internal/airplay` 或 `internal/daemon` 时，需兼顾：
  - `CGO_ENABLED=0`（纯 Go）与 `CGO_ENABLED=1`（CGO）；
  - `no_gstreamer`（macOS/Windows 原生采集与无 GStreamer 构建）与 `fdk_aac`（FDK-AAC 音频编码）；
  - 平台文件后缀约定（`_linux`、`_darwin`、`_windows`、`_other`、`_unix`）。
- **测试边界**：`cmd/doubletake-test-receiver` 仅限开发与测试用途，不得引入默认发布路径。

## 构建与验证命令

依据 [Makefile](Makefile) 与 [docs/development.md](docs/development.md)：

- 默认构建（链接 GStreamer）：`make`（产物位于 `bin/doubletake`）
- 无 GStreamer 原生构建：`make doubletake-native`
- 构建诊断接收端：`make doubletake-test-receiver`
- 完整测试（默认后端）：`make test`
- 纯 Go 测试（不链接 GStreamer）：`make test-go`
- 静态检查与竞态检测：
  - `CGO_ENABLED=1 go vet -tags fdk_aac ./...`
  - `CGO_ENABLED=1 go test -race -tags fdk_aac ./...`
- 接收端回归矩阵（无需真实硬件）：
  - `go test ./internal/airplay -run 'Test(Receiver|LegacyTransientPairing|RawPairVerify)' -count=1`
  - `CGO_ENABLED=1 go test -tags fdk_aac ./internal/airplay -run '^TestReceiverHeadless' -v`
- **音频服务测试约束**：声音服务器集成测试须通过 `DOUBLETAKE_TEST_PULSE_SERVER` 指向**私有** PulseAudio 或 pipewire-pulse 实例（或使用 `scripts/test-audio-output.sh`），普通测试不得修改宿主桌面音频路由或音量。

## 协作与沟通

- 默认使用简体中文进行回复与沟通。

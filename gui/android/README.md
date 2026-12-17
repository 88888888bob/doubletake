# Doubletake Android Client

面向 Android 10+（API 29+）的原生 AirPlay 投屏客户端，采用 **Kotlin + Jetpack Compose** 负责界面、系统录屏（`MediaProjection` + `MediaCodec` 硬件编码）、系统内录（`AudioPlaybackCapture`）和局域网发现（`NsdManager`），底层通过 `gomobile bind` 复用 `internal/airplay` 核心协议栈。

## 目录结构

- `mobile/androidcore/`：面向 `gomobile bind` 的 Go 桥接包，封装配对、AirPlay 2 / RAOP 会话、ALAC 音频编码与自适应码率。
- `gui/android/`：Android Gradle 原生工程（`minSdk = 29`, `targetSdk = 35`）。

## 环境要求

1. Go（版本见根目录 `go.mod`）
2. Java 17
3. Android SDK（API 35）与 Android NDK（r27 等现代版本）
4. `gomobile`：
   ```bash
   go install golang.org/x/mobile/cmd/gomobile@latest
   go install golang.org/x/mobile/cmd/gobind@latest
   gomobile init
   ```

## 本地构建步骤

```bash
# 1. 编译 Go 核心 AAR 到 gui/android/app/libs/androidcore.aar
./scripts/build-android-core.sh

# 2. 使用 Gradle 编译 Debug APK
cd gui/android
gradle :app:assembleDebug
```

Windows PowerShell 可先运行：
```powershell
./scripts/build-android-core.ps1
```

## GitHub Actions 自动构建

推送分支后，工作流 `.github/workflows/build-android.yml` 会自动执行：
1. `GOOS=android GOARCH=arm64` 交叉编译与 `go vet` 检查
2. 外部音视频桥接与 `mobile/androidcore` 端到端单元测试
3. `gomobile bind` 生成 `androidcore.aar`
4. Gradle 编译并上传 `app-debug.apk` 与 `androidcore.aar` 构建产物

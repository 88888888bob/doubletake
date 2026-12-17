$ErrorActionPreference = "Stop"

$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$OutAar = Join-Path $RootDir "gui\android\app\libs\androidcore.aar"

if (-not (Get-Command gomobile -ErrorAction SilentlyContinue)) {
    throw "gomobile not found. Install with: go install golang.org/x/mobile/cmd/gomobile@latest"
}
if (-not (Get-Command gobind -ErrorAction SilentlyContinue)) {
    throw "gobind not found. Install with: go install golang.org/x/mobile/cmd/gobind@latest"
}
if ([string]::IsNullOrWhiteSpace($env:ANDROID_NDK_HOME) -and [string]::IsNullOrWhiteSpace($env:ANDROID_NDK_ROOT)) {
    throw "ANDROID_NDK_HOME or ANDROID_NDK_ROOT must be set"
}

$OutDir = Split-Path -Parent $OutAar
if (-not (Test-Path $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
}

Push-Location $RootDir
try {
    go list -m golang.org/x/mobile *> $null
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Adding golang.org/x/mobile/bind for gomobile bind..."
        go get golang.org/x/mobile/bind@latest
        if ($LASTEXITCODE -ne 0) { throw "go get golang.org/x/mobile/bind failed" }
    }

    Write-Host "Building $OutAar..."
    gomobile bind `
        -target=android/arm64,android/arm `
        -androidapi 29 `
        -tags no_gstreamer `
        -o $OutAar `
        ./mobile/androidcore
    if ($LASTEXITCODE -ne 0) { throw "gomobile bind failed" }
} finally {
    Pop-Location
}

Write-Host "Built $OutAar"

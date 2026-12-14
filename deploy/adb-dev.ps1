# ADB 反向代理一键联调：把手机的 127.0.0.1:18766 接回宿主机的 agy-bridge。
#
#   pwsh -File deploy/adb-dev.ps1                 # 起 bridge + adb reverse + 装 APK
#   pwsh -File deploy/adb-dev.ps1 -SkipBridge     # 桥接已在跑，只做 reverse
#   pwsh -File deploy/adb-dev.ps1 -Serial emulator-5554
#
# 手机会话里填的地址就是 http://127.0.0.1:18766 —— 仍然要过 HMAC 鉴权，
# adb reverse 只是把 TCP 接回来，不降低任何安全要求。

param(
  [string]$Serial = "",
  [int]$Port = 18766,
  [switch]$SkipBridge,
  [switch]$SkipInstall,
  # Explicit APK to install. Empty = the current Compose deliverable
  # (android-compose release output).
  [string]$ApkPath = ""
)

$ErrorActionPreference = "Stop"
$repo = Split-Path -Parent $PSScriptRoot   # deploy/ 的上一级就是仓库根

function Fail($msg) { Write-Host "✗ $msg" -ForegroundColor Red; exit 1 }
function Ok($msg)   { Write-Host "✓ $msg" -ForegroundColor Green }

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
  $adb = "adb"   # 交给 PATH
}

# --- 0. 设备 ---
$devices = & $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\tdevice$" }
if (-not $devices) { Fail "没有已连接的设备/模拟器。请先启动模拟器或插上手机并开启 USB 调试。" }
$target = if ($Serial) { $Serial } else { ($devices[0] -split "\t")[0] }
Ok "使用设备 $target"

# --- 1. bridge ---
if (-not $SkipBridge) {
  $exe = Join-Path $repo "bridge\agy-bridge.exe"
  if (-not (Test-Path $exe)) {
    Write-Host "→ 编译 agy-bridge…"
    Push-Location (Join-Path $repo "bridge")
    try { go build -o $exe ./cmd/agy-bridge } finally { Pop-Location }
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $exe)) { Fail "agy-bridge 编译失败" }
  }
  $listening = (Test-NetConnection -ComputerName 127.0.0.1 -Port $Port -WarningAction SilentlyContinue).TcpTestSucceeded
  if (-not $listening) {
    Write-Host "→ 后台启动 agy-bridge（仅 127.0.0.1:$Port）…"
    Start-Process -FilePath $exe -ArgumentList "serve", "-addr", "127.0.0.1:$Port" -WindowStyle Hidden
    Start-Sleep -Seconds 1
  }
  Ok "agy-bridge 在 127.0.0.1:$Port"
}

# --- 2. adb reverse ---
& $adb -s $target reverse "tcp:$Port" "tcp:$Port" | Out-Null
if ($LASTEXITCODE -ne 0) { Fail "adb reverse 失败" }
Ok "adb reverse tcp:$Port -> tcp:$Port"

# --- 3. 装 APK（默认 Compose 主线产物）---
if (-not $SkipInstall) {
  $apkFile = $null
  if ($ApkPath) {
    if (-not (Test-Path $ApkPath)) { Fail "指定的 APK 不存在：$ApkPath" }
    $apkFile = Get-Item $ApkPath
  } else {
    $releaseDir = Join-Path $repo "android-compose\app\build\outputs\apk\release"
    $candidates = @()
    if (Test-Path $releaseDir) {
      $candidates = Get-ChildItem $releaseDir -Filter "agy-android-*.apk" -ErrorAction SilentlyContinue
      if (-not $candidates) {
        $candidates = Get-ChildItem $releaseDir -Filter "app-release.apk" -ErrorAction SilentlyContinue
      }
    }
    $apkFile = $candidates | Sort-Object LastWriteTime -Descending | Select-Object -First 1
  }
  if ($apkFile) {
    Write-Host "→ 安装 $($apkFile.FullName)"
    $installOut = & $adb -s $target install -r $apkFile.FullName 2>&1
    if ($LASTEXITCODE -ne 0 -or $installOut -notmatch 'Success') {
      Fail "安装失败：$installOut"
    }
    Ok "已安装 $($apkFile.Name)"
  } else {
    Write-Host "! 没找到 Compose APK，跳过安装。先构建：`n  cd android-compose; .\gradlew.bat agyComposeReleaseApk`n  或显式指定：-ApkPath <path>"
  }
}

Write-Host ""
Write-Host "手机端：打开 App，左下角齿轮进「设置与连接」，用 6 位配对码或扫码配对（电脑上跑 agy-bridge pair -qr 生成）." -ForegroundColor Cyan

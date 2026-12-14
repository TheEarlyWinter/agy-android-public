<#
.SYNOPSIS
  agy-android 宿主机守护：只看护本仓的 agy-bridge（18766）与本仓 frpc
  （deploy\vps-tunnel\frpc.local.toml 存在时才带），崩溃 5 秒自拉起。

  隔离红线：
  - 只按「本仓 exe 的完整路径」匹配进程，绝不按进程名通杀；
  - 绝不干扰宿主机上其他自建隧道或本地服务进程；
  - 18766 已被别的程序占用时只记日志、不抢端口、不启动第二个 bridge。
#>
param(
  [int]$Port = 18766,
  [int]$IntervalSec = 5
)

$ErrorActionPreference = "SilentlyContinue"
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$bridgeExe = Join-Path $repo "bridge\agy-bridge.exe"
$frpcExe = Join-Path $repo "deploy\vps-tunnel\frpc.exe"
$frpcCfg = Join-Path $repo "deploy\vps-tunnel\frpc.local.toml"
$logDir = Join-Path $repo "bridge\state"
$logFile = Join-Path $logDir "daemon.log"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Write-DaemonLog([string]$msg) {
  try {
    if ((Test-Path $logFile) -and ((Get-Item $logFile).Length -gt 5MB)) {
      Move-Item -Force $logFile "$logFile.1"
    }
    $line = "{0} {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $msg
    Add-Content -Path $logFile -Value $line -Encoding UTF8
  } catch { }
}

function Find-Ours([string]$exePath, [string]$argsPattern) {
  $procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
    Where-Object { $_.ExecutablePath -eq $exePath }
  if ($argsPattern) {
    $procs = $procs | Where-Object { $_.CommandLine -match $argsPattern }
  }
  return @($procs)
}

Write-DaemonLog "daemon started (repo=$repo port=$Port)"
while ($true) {
  try {
    # --- bridge：本仓 exe 且命令行带 serve 才算自己在跑 ---
    $bridge = Find-Ours $bridgeExe '\bserve\b'
    if ($bridge.Count -eq 0) {
      $listening = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue
      if ($listening) {
        Write-DaemonLog "port $Port already in use by another process; not starting a second bridge"
      } elseif (Test-Path $bridgeExe) {
        $p = Start-Process -FilePath $bridgeExe -WorkingDirectory (Join-Path $repo "bridge") -ArgumentList "serve", "-addr", "127.0.0.1:$Port", "-state", $logDir -WindowStyle Hidden -PassThru
        Write-DaemonLog "started agy-bridge pid=$($p.Id)"
      } else {
        Write-DaemonLog "bridge exe missing: $bridgeExe (build it first)"
      }
    }

    # --- frpc：只在本地配置存在时看护，且只认本仓 frpc.exe ---
    if (Test-Path $frpcCfg) {
      $frpc = Find-Ours $frpcExe $null
      if ($frpc.Count -eq 0) {
        if (Test-Path $frpcExe) {
          $p = Start-Process -FilePath $frpcExe -ArgumentList "-c", $frpcCfg -WindowStyle Hidden -PassThru
          Write-DaemonLog "started frpc pid=$($p.Id)"
        } else {
          Write-DaemonLog "frpc exe missing: $frpcExe"
        }
      }
    }
  } catch {
    Write-DaemonLog "loop error: $($_.Exception.Message)"
  }
  Start-Sleep -Seconds $IntervalSec
}

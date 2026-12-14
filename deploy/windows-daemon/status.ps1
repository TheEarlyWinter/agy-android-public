<#
.SYNOPSIS
  只读状态：本仓 bridge/frpc、端口监听归属与守护日志尾部。
  仅报告，不启动/不停止任何进程。
#>
param(
  [int]$Port = 18766
)

$ErrorActionPreference = "SilentlyContinue"
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$bridgeExe = Join-Path $repo "bridge\agy-bridge.exe"
$frpcExe = Join-Path $repo "deploy\vps-tunnel\frpc.exe"
$frpcCfg = Join-Path $repo "deploy\vps-tunnel\frpc.local.toml"
$logFile = Join-Path $repo "bridge\state\daemon.log"

function Show-Procs([string]$label, [string]$exePath, [string]$argsPattern) {
  $procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
    Where-Object { $_.ExecutablePath -eq $exePath }
  if ($argsPattern) {
    $procs = $procs | Where-Object { $_.CommandLine -match $argsPattern }
  }
  $procs = @($procs)
  if ($procs.Count -eq 0) {
    Write-Host "$label : 未运行" -ForegroundColor Yellow
  } else {
    foreach ($p in $procs) {
      Write-Host "$label : pid=$($p.ProcessId) $($p.CommandLine)" -ForegroundColor Green
    }
  }
}

function Show-Port([int]$port, [string]$label) {
  $conn = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue | Select-Object -First 1
  if (-not $conn) {
    Write-Host "$label : 无监听" -ForegroundColor Yellow
    return
  }
  $proc = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
  $name = if ($proc) { $proc.ProcessName } else { "?" }
  Write-Host "$label : 监听中 pid=$($conn.OwningProcess) ($name) $($conn.LocalAddress):$port" -ForegroundColor Green
}

Write-Host "== agy-android 宿主机守护状态（仓库 $repo）==" -ForegroundColor Cyan
Show-Procs "agy-bridge   " $bridgeExe '\bserve\b'
if (Test-Path $frpcCfg) {
  Show-Procs "frpc (本仓)  " $frpcExe $null
} else {
  Write-Host "frpc (本仓)  : 无本地配置 frpc.local.toml，仅看护 bridge" -ForegroundColor Yellow
}
$daemon = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
  Where-Object { $_.CommandLine -match 'agy-daemon\.ps1' })
if ($daemon.Count -eq 0) {
  Write-Host "守护进程     : 未运行（未装自启或已停）" -ForegroundColor Yellow
} else {
  Write-Host "守护进程     : pid=$($daemon[0].ProcessId)" -ForegroundColor Green
}
Write-Host ""
Show-Port $Port "端口 $Port (agy)"

if (Test-Path $logFile) {
  Write-Host ""
  Write-Host "--- daemon.log 尾部 ---" -ForegroundColor Cyan
  Get-Content $logFile -Tail 10
} else {
  Write-Host ""
  Write-Host "--- daemon.log 尚不存在（守护未启动过）---" -ForegroundColor Yellow
}

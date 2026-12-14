<#
.SYNOPSIS
  安装开机自启：当前用户登录时静默（无黑框）拉起 agy-daemon.ps1。
  平滑接管：已经在跑的本仓 bridge/frpc 会被守护进程认领，不会起第二份；
  不会触碰宿主机上任何其他进程与端口。
#>
param(
  [string]$TaskName = "agy-android-daemon",
  [int]$Port = 18766
)

$ErrorActionPreference = "Stop"
$daemon = Join-Path $PSScriptRoot "agy-daemon.ps1"
if (-not (Test-Path $daemon)) { throw "找不到守护脚本：$daemon" }

$action = New-ScheduledTaskAction -Execute "powershell.exe" `
  -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$daemon`" -Port $Port"
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
  -StartWhenAvailable -ExecutionTimeLimit ([TimeSpan]::Zero)
Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger `
  -Settings $settings -Description "agy-android: agy-bridge + frpc supervisor (deploy/windows-daemon)" -Force | Out-Null
Write-Host "已注册计划任务 $TaskName（登录自启）" -ForegroundColor Green

# 立刻起一份守护：它会认领已在跑的进程，不会重复启动。
$running = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
  Where-Object { $_.CommandLine -match 'agy-daemon\.ps1' }
if (-not $running) {
  Start-Process powershell.exe -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", `
    "-WindowStyle", "Hidden", "-File", "`"$daemon`"", "-Port", $Port -WindowStyle Hidden
  Write-Host "守护已在后台启动（日志 bridge\state\daemon.log）" -ForegroundColor Green
} else {
  Write-Host "守护已在运行，跳过重复启动" -ForegroundColor Yellow
}
Write-Host "卸载：powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\uninstall-autostart.ps1"
Write-Host "状态：powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\status.ps1"

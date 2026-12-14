<#
.SYNOPSIS
  卸载自启：注销计划任务并停掉守护脚本本身。
  不动正在跑的 agy-bridge / frpc（它们继续服务，只是没人再看护），
  也不影响宿主机上的其他服务。
#>
param(
  [string]$TaskName = "agy-android-daemon"
)

$ErrorActionPreference = "SilentlyContinue"
if (Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue) {
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
  Write-Host "已注销计划任务 $TaskName" -ForegroundColor Green
} else {
  Write-Host "计划任务 $TaskName 不存在，跳过" -ForegroundColor Yellow
}

$daemonProcs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
  Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match 'agy-daemon\.ps1' }
foreach ($p in $daemonProcs) {
  Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
  Write-Host "已停守护脚本 pid=$($p.ProcessId)" -ForegroundColor Green
}
Write-Host "agy-bridge 与 frpc 未动，状态：powershell -NoProfile -ExecutionPolicy Bypass -File deploy\windows-daemon\status.ps1" -ForegroundColor Cyan

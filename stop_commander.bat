@echo off
setlocal
echo Releasing port 8792 and stopping old J.A.R.V.I.S. Watch Commander processes...
powershell -NoProfile -Command "$pids = @(Get-NetTCPConnection -LocalPort 8792 -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique); $pids += @(Get-CimInstance Win32_Process | Where-Object { $_.Name -like 'python*' -and ($_.CommandLine -like '*commander_server*') } | Select-Object -ExpandProperty ProcessId); $pids = $pids | Select-Object -Unique; if (-not $pids) { Write-Host 'No process on port 8792.'; exit 0 }; $needAdmin = $false; foreach ($p in $pids) { try { Stop-Process -Id $p -Force -ErrorAction Stop } catch { $needAdmin = $true } }; if ($needAdmin) { $list = ($pids -join ','); Start-Process powershell -ArgumentList \"-NoProfile -Command Stop-Process -Id $list -Force\" -Verb RunAs -Wait }"
echo Done. Port 8792 is clear.
pause
endlocal

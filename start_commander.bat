@echo off
setlocal
cd /d "%~dp0"
set "PY=%~dp0.venv\Scripts\python.exe"
if not exist "%PY%" (
  echo [ERROR] Python 3.12 venv not found at %PY%
  pause
  exit /b 1
)
start "JARVIS-Watch-Commander" /B "%PY%" -m server.commander_server
echo Started J.A.R.V.I.S. Watch Commander on port 8792 (logs\commander.log).
endlocal

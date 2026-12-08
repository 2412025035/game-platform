@echo off
rem Starts the local web UI (ProtoGenWebMain). Same script as the CLI, with -Web.
rem Optional: proto-gen-web.cmd -Port 8768
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0proto-gen.ps1" -Web %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%

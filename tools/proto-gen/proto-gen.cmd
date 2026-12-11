@echo off
rem Thin wrapper so the tool can be started by double-click or from any shell.
rem All logic lives in proto-gen.ps1 (same directory); this file only forwards arguments.
rem Works in both layouts: source tree (game-platform\tools\proto-gen) and release package (<pkg>\bin).
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0proto-gen.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%

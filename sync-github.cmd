@echo off
rem Thin wrapper so the sync can be run by double-click or from any shell.
rem All logic lives in sync-github.ps1; this file only forwards arguments.
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0sync-github.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%

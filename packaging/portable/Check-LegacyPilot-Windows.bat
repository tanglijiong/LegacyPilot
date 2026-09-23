@echo off
setlocal
chcp 65001 >nul
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0Check-LegacyPilot-Windows.ps1"
pause
exit /b %errorlevel%

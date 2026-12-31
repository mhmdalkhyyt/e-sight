@echo off
rem Double-click with the phone plugged in: puts the newest app build on the phone and copies log dumps back.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0phone-sync.ps1" %*
echo.
pause

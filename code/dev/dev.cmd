@echo off
rem E-sight dev simulator launcher for Windows (cmd). Same arguments as dev.ps1.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dev.ps1" %*

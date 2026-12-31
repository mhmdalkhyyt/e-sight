@echo off
rem E-sight PC runner launcher for Windows (cmd). Same arguments as clips.ps1.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0clips.ps1" %*

# E-sight dev simulator launcher for Windows (PowerShell)
#   .\dev\dev.ps1 C:\videos\drive.mp4 --detect-fps 4
# First run creates code\.venv-dev and installs requirements-dev.txt.
$ErrorActionPreference = "Stop"
$code = Split-Path -Parent $PSScriptRoot
$venv = Join-Path $code ".venv-dev"
$py = Join-Path $venv "Scripts\python.exe"
if (-not (Test-Path $py)) {
    Write-Host "Creating $venv ..."
    python -m venv $venv
    & $py -m pip install --upgrade pip
    & $py -m pip install -r (Join-Path $code "requirements-dev.txt")
}
& $py (Join-Path $PSScriptRoot "simulate.py") @args
exit $LASTEXITCODE

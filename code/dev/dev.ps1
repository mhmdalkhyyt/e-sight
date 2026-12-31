# E-sight dev simulator launcher for Windows (PowerShell)
#   .\dev\dev.ps1 C:\videos\drive.mp4 --detect-fps 4
# If scripts are blocked on this PC, use dev\dev.cmd instead (same arguments).
# First run creates code\.venv-dev and installs requirements-dev.txt; it
# installs again whenever requirements-dev.txt changes or an install failed.
$ErrorActionPreference = "Stop"
$code = Split-Path -Parent $PSScriptRoot
$venv = Join-Path $code ".venv-dev"
$py = Join-Path $venv "Scripts\python.exe"
$req = Join-Path $code "requirements-dev.txt"
$stamp = Join-Path $venv "installed.txt"

if (-not (Test-Path $py)) {
    # Prefer the Python launcher (py), fall back to python on PATH
    Write-Host "Creating $venv ..."
    if (Get-Command py -ErrorAction SilentlyContinue) { & py -3 -m venv $venv }
    elseif (Get-Command python -ErrorAction SilentlyContinue) { & python -m venv $venv }
    else { throw "Python not found. Install Python 3.11-3.13 from python.org (tick 'Add to PATH')." }
    if ($LASTEXITCODE -ne 0) { throw "Could not create $venv" }
}

$reqHash = (Get-FileHash $req).Hash
if (-not (Test-Path $stamp) -or (Get-Content $stamp -Raw).Trim() -ne $reqHash) {
    Write-Host "Installing requirements-dev.txt (first run takes a few minutes) ..."
    & $py -m pip install --upgrade pip
    & $py -m pip install -r $req
    if ($LASTEXITCODE -ne 0) { throw "pip install failed; fix the error above and run again" }
    Set-Content $stamp $reqHash
}

& $py (Join-Path $PSScriptRoot "simulate.py") @args
exit $LASTEXITCODE

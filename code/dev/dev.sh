#!/bin/bash
# E-sight dev simulator launcher for Linux/macOS
#   ./dev/dev.sh ~/videos/drive.mp4 --detect-fps 4
# First run creates code/.venv-dev and installs requirements-dev.txt; it
# installs again whenever requirements-dev.txt changes or an install failed.
set -e
CODE="$(cd "$(dirname "$0")/.." && pwd)"
VENV="$CODE/.venv-dev"
REQ="$CODE/requirements-dev.txt"
if [ ! -x "$VENV/bin/python" ]; then
    echo "Creating $VENV ..."
    python3 -m venv "$VENV"
fi
HASH="$(cksum < "$REQ")"
if [ ! -f "$VENV/installed.txt" ] || [ "$(cat "$VENV/installed.txt")" != "$HASH" ]; then
    echo "Installing requirements-dev.txt ..."
    "$VENV/bin/pip" install --upgrade pip
    "$VENV/bin/pip" install -r "$REQ"
    echo "$HASH" > "$VENV/installed.txt"
fi
exec "$VENV/bin/python" "$CODE/dev/simulate.py" "$@"

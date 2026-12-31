#!/bin/bash
# E-sight dev simulator launcher for Linux/macOS
#   ./dev/dev.sh ~/videos/drive.mp4 --detect-fps 4
# First run creates code/.venv-dev and installs requirements-dev.txt.
set -e
CODE="$(cd "$(dirname "$0")/.." && pwd)"
VENV="$CODE/.venv-dev"
if [ ! -x "$VENV/bin/python" ]; then
    echo "Creating $VENV ..."
    python3 -m venv "$VENV"
    "$VENV/bin/pip" install --upgrade pip
    "$VENV/bin/pip" install -r "$CODE/requirements-dev.txt"
fi
exec "$VENV/bin/python" "$CODE/dev/simulate.py" "$@"

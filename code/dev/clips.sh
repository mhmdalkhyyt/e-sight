#!/usr/bin/env bash
# E-sight PC runner launcher for Linux/macOS. Same arguments as clips.ps1 (except --with-pi).
# Needs Java 17+ on PATH and the models in kotlin/models (kotlin/tools/export_onnx.py, or the
# phone-probe-latest release). Results go to code/dev/out/.
set -euo pipefail
dev="$(cd "$(dirname "$0")" && pwd)"
kotlin="$(cd "$dev/../../kotlin" && pwd)"
mkdir -p "$dev/out"
stamp="$(date +%Y%m%d-%H%M%S)"
"$kotlin/gradlew" -p "$kotlin" --quiet :sim:installDist
extra=()
[[ " $* " == *" --csv "* ]] || extra+=(--csv "$dev/out/clips-$stamp.csv")
[[ " $* " == *" --trace "* ]] || extra+=(--trace "$dev/out/trace-$stamp.jsonl")
exec "$kotlin/sim/build/install/esight-sim/bin/esight-sim" --models "$kotlin/models" "$@" "${extra[@]}"

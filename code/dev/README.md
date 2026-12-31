# E-sight PC clip runner

Runs video clips (or phone traces) through the **same Kotlin decision code** (`kotlin/core`) and the **same YOLO11n weights** as the phone app, with no preview window (the phone app is the visual simulator). Prints per-clip and total numbers, writes CSV and `esight-trace v1` JSONL files to `code/dev/out/`, and can feed `led_node.py` over UDP.

Nothing in this folder is needed on the Pi. The old Python simulator (`simulate.py`, `dev.cmd`, the Pi 320 NCNN model) was retired once this runner was verified on Windows; see `docs/HISTORY.md` (last all-on-Pi commit: `23a919c`).

## Quick start (Windows)

From `code\`:

```powershell
.\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4       # one clip
.\dev\clips.cmd dev\videos\JAAD_clips                      # a whole folder
.\dev\clips.cmd dev\videos\JAAD_clips --set detect.conf=0.4
.\dev\clips.cmd --replay ..\phone-test\logs\trace_*.jsonl  # replay a phone trace
.\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4 --with-pi
```

On the first run, `clips.ps1` downloads a Java 21 JDK (Eclipse Temurin, into `%LOCALAPPDATA%\e-sight\jdk`) if no JDK 17–23 is installed, fetches `yolo11n_640.onnx` and `yolo11n_320.onnx` from the `phone-probe-latest` GitHub release using this PC's GitHub sign-in, and builds `kotlin/sim` incrementally with Gradle.

## Linux / macOS

```bash
cd code
./dev/clips.sh dev/videos/JAAD_clips/video_0001.mp4
```

Requires Java 17–23 on `PATH` and the ONNX models in `kotlin/models/` (download from `phone-probe-latest` or export with `kotlin/tools/export_onnx.py`).

## Driving an LED node

Pass `--send HOST[:PORT]` (with optional `--realtime`) to send each frame's shown targets as [detection-link](../../docs/detection-link.md) messages over UDP:

```powershell
# Local desk test (starts led_node.py --test in its own window)
.\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4 --with-pi

# Real Pi on the same Wi-Fi (run sudo ./run.sh on the Pi first)
.\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4 --send 192.168.1.20 --realtime
```

## Options

| Flag | What it does |
|---|---|
| `--set KEY=VALUE` | Override a key from `kotlin/core/.../esight.properties` (repeatable; unknown keys are refused) |
| `--settings FILE` | Load settings from a custom `.properties` file |
| `--replay` | Replay one or more `esight-trace v1` JSONL files through `kotlin/core` without running the model |
| `--csv FILE` | Write per-clip metrics CSV (default: `code/dev/out/clips-<stamp>.csv`) |
| `--trace FILE` | Write `esight-trace v1` JSONL (default: `code/dev/out/trace-<stamp>.jsonl`) |
| `--send HOST[:PORT]` | Send shown targets over UDP to an LED node (default port 5005) |
| `--realtime` | Pace playback to video FPS (useful with `--send`) |
| `--with-pi` | Windows only: start `led_node.py --test` and add `--send 127.0.0.1 --realtime` |

# E-sight dev simulator

Play a real video on your PC through the same detection-to-LED logic the Pi
runs, with the 60-LED strip drawn as a HUD over the video.

Nothing in this folder is needed on the Pi, and `requirements-dev.txt` is
never installed there.

## What is shared with the Pi

| Pi code | Used by the simulator as |
|---|---|
| `config.yaml` | starting config; you override parts of it |
| `detector.py` (`create_detector`) | the same NCNN model by default, or any Ultralytics model |
| `detection.py` (`map_detections_to_leds`, `rejection_reason`) | the safety filters and box-to-LED mapping |
| `led_display.py` (`LEDDisplay`) | the LED hold time, neighbour colours and render logic |

Only the camera and the strip are swapped: frames come from a video file,
and `LEDDisplay` writes to an in-memory `VirtualStrip` instead of GPIO.
LED timing runs on video time, so pausing or a slow PC doesn't change what
the strip shows.

## Quick start (Windows)

```powershell
cd e-sight\code
.\dev\dev.ps1 C:\videos\drive.mp4
```

If PowerShell says running scripts is disabled, use `.\dev\dev.cmd` with the
same arguments. The first run creates `code\.venv-dev` and installs
`requirements-dev.txt` (Python 3.11 to 3.13); it installs again if that file
changes or an install failed. The NCNN model the Pi uses is in the repo, so no
model download is needed for the default run.
On Linux/macOS use `./dev/dev.sh` the same way. Or by hand:

```bash
python -m venv .venv-dev
.venv-dev/Scripts/pip install -r requirements-dev.txt   # bin/pip on Linux/macOS
.venv-dev/Scripts/python dev/simulate.py C:/videos/drive.mp4
```

Keys in the window: **space** pause, **n** step one frame, **b** boxes on/off,
**s** screenshot to `dev/out/`, **q** or **Esc** quit.

## Settings

Every setting can be given as a launch argument, an environment variable,
or a line in `dev/.env` (copy `dev/.env.example`). The first one found wins,
in that order, then `config.yaml`. Relative paths are from `code/`.

| Argument | Environment | Default | What it does |
|---|---|---|---|
| `VIDEO` / `--video` | `ESIGHT_VIDEO` | | Video file, or webcam index like `0` |
| `--config` | `ESIGHT_CONFIG` | `config.yaml` | Config to start from |
| `--model` | `ESIGHT_MODEL` | Pi model from config | NCNN folder or `.param`, or `.pt`, `.onnx`, `.torchscript`, ... |
| `--backend` | `ESIGHT_BACKEND` | guessed from model | `ncnn` or `ultralytics` |
| `--device` | `ESIGHT_DEVICE` | auto | Ultralytics device: `cpu`, `0`, `cuda:0` |
| `--imgsz` | `ESIGHT_IMGSZ` | config | Model input size |
| `--conf` | `ESIGHT_CONF` | config | Confidence threshold |
| `--threads` | `ESIGHT_THREADS` | config | CPU threads for inference |
| `--detect-fps` | `ESIGHT_DETECT_FPS` | `0` | Emulate the Pi: detect N times per video second, results one detection late |
| `--pi-res` / `--no-pi-res` | `ESIGHT_PI_RES` | on | Shrink frames to `camera.width x height` before detection, like the Pi |
| `--speed` | `ESIGHT_SPEED` | `1` | Playback speed; `0` = as fast as possible |
| `--start` | `ESIGHT_START` | `0` | Start this many seconds in |
| `--loop` | `ESIGHT_LOOP` | off | Restart at the end |
| `--output` | `ESIGHT_OUTPUT` | | Also save the video with the HUD (.mp4) |
| `--headless` | `ESIGHT_HEADLESS` | off | No window; needs `--output` |
| `--hud` | `ESIGHT_HUD` | `bottom` | Strip at `bottom` or `top` |
| `--boxes` / `--no-boxes` | `ESIGHT_BOXES` | on | Detection boxes and the edge-margin frame |
| `--debug` | `ESIGHT_DEBUG` | off | Print every detection |
| `--send HOST[:PORT]` | `ESIGHT_SEND` | | Also send each frame's detections as [detection-link](../../docs/detection-link.md) messages over UDP to an LED node (port `link.udp_port`, 5005) |
| `--set KEY=VALUE` | `ESIGHT_SET` (`;`-separated) | | Override any config value, e.g. `led.duration=1.0` |
| `--env-file` | `ESIGHT_ENV_FILE` | `dev/.env` | Read a different .env |

## Examples

```bash
# The Pi's exact setup at the Pi's speed (use the FPS the Pi prints; 4 is a guess for a 3B+)
python dev/simulate.py drive.mp4 --detect-fps 4

# A bigger model on the GPU, full-resolution detection
python dev/simulate.py drive.mp4 --model yolo11s.pt --device 0 --imgsz 640 --no-pi-res

# Try other filter and LED settings without touching config.yaml
python dev/simulate.py drive.mp4 --set safety.edge_margin=0.05 --set led.duration=1.0

# Render to a file, no window (CI, or to share a clip)
python dev/simulate.py drive.mp4 --headless --output dev/out/run.mp4
```

`yolo11n.pt`, `yolo11s.pt` and other official names are downloaded by
Ultralytics on first use.

## Driving an LED node (phone + Pi setup)

`--send` makes the simulator act like the phone: every video frame it sends
the accepted detections as bearings to an LED node, which lights its strip.
Bearings assume the video covers `calibration.fov_degrees`, so an
uncalibrated node lights the same LEDs as the HUD (give or take one).

```powershell
# Everything on this PC: LED node in one terminal (strip drawn in the console)...
python led_node.py --test
# ...the simulator in another
.\dev\dev.cmd drive.mp4 --send 127.0.0.1

# The real strip: on the Pi (same Wi-Fi), set mode.role: led_node and run
#   sudo ./run.sh            (or: sudo python3 led_node.py)
# then on the PC
.\dev\dev.cmd drive.mp4 --send 192.168.1.20
```

With `--send` the HUD gets one more line with the LED node's own report: link
up or down, messages per second, lost messages, which LEDs it lit, its
temperature and undervoltage. "no status" means the node isn't reachable.

Pause the video or close the simulator and the node's strip goes dark within
`link.timeout` (0.5 s), then shows the dim idle marker after 2 s. Windows may
ask to allow Python through the firewall the first time `led_node.py` listens.

## Reading the HUD

- Green box: a person that passed the safety filters, with the LED it lights.
  A line runs from the box to that LED.
- Grey box: a person the filters dropped, with the reason: `edge` (box enters
  the `safety.edge_margin` border), `area` (smaller than
  `safety.min_detection_area` at camera resolution) or `confidence`.
- Thin grey frame: the edge margin.
- With `--detect-fps`, boxes trail the video on purpose: on the Pi a result
  arrives one inference later than the frame it was taken from.

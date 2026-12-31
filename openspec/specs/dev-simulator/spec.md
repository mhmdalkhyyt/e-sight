# dev-simulator Specification

## Purpose
Let a developer play a real video (or webcam) on a PC through the same detection-to-LED logic the Pi runs, with the 60-LED strip drawn as a HUD over the video. Describes `code/dev/` (`simulate.py`, `hud.py`, `settings.py`, launchers) on master. Nothing in `code/dev/` is installed or used on the Pi. **Being replaced:** the open change `split-phone-detector-pi-led` removes the all-on-Pi parts of this spec (step 6 code removal done 2026-12-31); read its delta spec for the current behaviour until the change is archived.

## Requirements

### Requirement: Shared logic with the Pi
The simulator SHALL use the Pi's `config.yaml`, `create_detector`, `map_detections_to_leds`/`rejection_reason` and `LEDDisplay`, replacing only the frame source (a video file or webcam index) and the strip (an in-memory strip drawn on screen). LED timing SHALL follow video time, so pausing or a slow PC does not change what the strip shows.

#### Scenario: Default run
- **WHEN** the simulator starts with only a video path
- **THEN** it uses the NCNN model and filters from `config.yaml`, exactly as the Pi would

### Requirement: Layered settings
Every setting SHALL be settable as a launch argument, an `ESIGHT_*` environment variable, or a line in `dev/.env`, with that order of precedence, and then `config.yaml`. `--set KEY=VALUE` (or `ESIGHT_SET`, `;`-separated) SHALL override any config value.

#### Scenario: Model chosen by environment
- **WHEN** `ESIGHT_MODEL=yolo11s.pt` is set and no `--model` argument is given
- **THEN** the simulator loads `yolo11s.pt` with the Ultralytics backend

### Requirement: HUD overlay
The simulator SHALL draw the LED strip over the video and, when boxes are on, draw accepted detections with the LED they light and dropped detections with the reason (`edge`, `area` or `confidence`), plus the edge-margin frame.

#### Scenario: Person dropped at the edge
- **WHEN** a person box enters the `safety.edge_margin` border
- **THEN** it is drawn grey and labelled `edge`, and no LED lights for it

### Requirement: Pi speed emulation
With `--detect-fps N` the simulator SHALL run detection only N times per video second and show each result one detection late, as on the Pi; with Pi resolution on (default) it SHALL shrink frames to `camera.width x camera.height` before detection.

#### Scenario: Emulating a Pi 3B+
- **WHEN** the simulator runs with `--detect-fps 4`
- **THEN** boxes and LEDs update about 4 times per video second and trail the video

### Requirement: Windows-friendly launch
`dev/dev.ps1` and `dev/dev.cmd` (Windows) and `dev/dev.sh` (Linux/macOS) SHALL create `code/.venv-dev`, install `requirements-dev.txt` when it is new, changed or a previous install failed, and run the simulator with the given arguments.

#### Scenario: First run on Windows
- **WHEN** the user runs `.\dev\dev.cmd C:\videos\drive.mp4` from `code`
- **THEN** the virtual environment is created, dependencies installed, and the video plays with the HUD

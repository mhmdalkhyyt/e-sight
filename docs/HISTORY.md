# How E-sight got here

A short history for anyone (person or AI agent) picking the project up later: what was built, what was tried, what was measured, and why things were dropped. The code itself is described in `AGENTS.md` and the specs in `openspec/specs/`.

Numbers marked *measured* were measured; where they were measured is said. Numbers marked *estimate* were not measured.

## The idea

A camera watches the road ahead. A YOLO person detector finds pedestrians, and the horizontal position of each one lights one LED on a 60-LED addressable strip on the dashboard, so the driver sees roughly where a person is without looking at a screen. The original brief is in `Orion.prompt`.

## Phase 1: proof of concept on the Pi (December 2024)

- Hardware: Raspberry Pi 3B+, a camera, a 1 m 60-LED WS281x strip (believed to be a Luxor strip; not confirmed), jumper wires.
- `detection.py` ran YOLO (Ultralytics, a 640 px TorchScript YOLO11n) on camera frames on the Pi, and called `interface.py` through `sudo` in a subprocess to light an LED. An older experiment with YOLOv8 on OpenVINO lived in `code/Notebooks/`. Docker files for ARM64 were added.
- Concept sketches of the windscreen view are `docs/visualization.png` and `docs/vis2.png`. A PIR motion sensor (HC-SR501, notes in `docs/ir_sensor.md`) was considered to wake detection only when someone is near; it was never built.
- It worked as a demo ("working detection with addressable led", 2024-12-27) but had bugs: it detected class 1 (bicycle) instead of 0 (person), a `rint` typo, and broken subprocess error checks.

## Phase 2: "gen2" clean-up

The `gen2` rewrite (see `CHANGELOG.md`, 2.0.0) fixed those bugs and added `config.yaml`, a `--test` mode with a terminal LED simulator, in-process LED control, `run.sh`, `install.sh` and a systemd service. Docker was dropped because GPIO in a container needs privileged mode and adds overhead on a small board.

## Phase 3: making the Pi fast enough (October to December 2026)

Goal: keep everything on a Pi 3B+ (1 GB RAM). The bottleneck analysis found the main costs and fixes:

| Change | Result |
|---|---|
| 640 px TorchScript → YOLO11n NCNN at 320 px | 73.7 ms → 20.7 ms per frame, *measured on a 4-thread x86 machine*, not a Pi. A Pi 3B+ was *estimated* to be 15-30x slower. |
| Drop PyTorch/Ultralytics, run the ncnn runtime directly | Peak memory about 1.1 GB → about 155 MB, *measured on x86* |
| Always detect on the newest camera frame | Before, the camera buffer made detections seconds old (*estimate* from the buffer size and the frame time) |
| LED rendering in its own thread, exit after repeated LED failures | The strip no longer fell behind the camera |

A PC dev simulator (`code/dev/simulate.py`) was added to play real driving videos (JAAD clips) through the same detection-to-LED logic with the strip drawn over the video.

**None of this was ever measured on a real Pi 3B+.**

## Why the all-on-Pi design was dropped (31 December 2026)

1. **The small model misses people.** In JAAD clips the 320 px model missed most pedestrians: 28% recall on 9 clips against a large reference model, versus 70% for the 640 px model (*measured on x86*). A woman about 11x45 px at 320 px input scored at most 0.10. The 640 px model costs about 3.2x as much compute, which the Pi 3B+ cannot afford at a useful frame rate. A road-band crop was also tried (64% recall at about today's cost) but depends on the camera mount.
2. **The phone is far stronger.** The owner's phone (a Samsung Galaxy S23+) already sits in a car mount and has an AI accelerator (NPU). Running detection there allows the 640 px model.
3. **Fewer cables in the car.** The Pi no longer needs a camera; it only needs power and the LED strip.

Alternatives that were looked at and rejected:

- **Rust rewrite of the Pi program**: *estimated* +2-8% FPS on a 3B+, because inference dominates the time. Ruled out on 2026-12-31 and not to be proposed again.
- **The car's CarPlay/Android Auto screen with dashcam as the camera**: the unit has no published SDK or live stream, so only an unsupported hack would work. Android Auto video only goes from phone to screen, never back.
- **A stronger board (Pi 5, AI HAT+, AI Camera)**: possible, but the phone was already there. Note: the `rpi_ws281x` LED driver does not work on a Pi 5 (it would need SPI).
- **Cloud or other offloading**: rejected for delay and reliability in a car.

## The current design

The plan is the OpenSpec change `openspec/changes/split-phone-detector-pi-led/` (proposal, design and six steps in `tasks.md`):

- **Phone** (Kotlin app): camera, YOLO11n 640 on the NPU, picking and tracking people, the direction (bearing) of each person.
- **Link**: a small binary message (format in `docs/detection-link.md`) over Bluetooth Low Energy in the car, or UDP for development.
- **Pi** (`code/led_node.py`, started by `esight.py`): turns bearings into LEDs with a calibration, lights the strip, goes dark when messages stop, and writes a crash-safe log.
- **Simulator**: the phone app itself. It plays video clips (for example JAAD) through the real model on the real NPU, shows the target LEDs and saves logs. The PC only gets a windowless test runner that runs clips through the same shared Kotlin decision code and reports numbers (chosen 2026-12-31). Because of that, every feature is designed to be debugged from its logs.

## Clean-up of the Pi-only code (step 6, started early)

The all-on-Pi program was removed from the Pi side: the camera reader, the detection main loop, the standalone mode switch (`mode.role`) and the camera, detection, performance and safety settings in `config.yaml`. Also removed: Docker files, the OpenVINO notebooks, the old 640 px TorchScript model, `test.sh`, sample frames and small unrelated scripts.

The Python dev simulator still uses the old detector, so `detector.py`, the box-to-LED rules (`dev/detection_rules.py`) and the 320 px NCNN model moved to `code/dev/`. They go once the shared Kotlin decision code and the windowless PC test runner work.

**To see or run the old all-on-Pi program**, check out commit `23a919c` (the last one with `detection.py`, `camera.py` and the standalone mode, on top of the LED node) or `e578b19` on master (before the LED node). In those versions `./test.sh video.mp4` runs it with simulated LEDs.

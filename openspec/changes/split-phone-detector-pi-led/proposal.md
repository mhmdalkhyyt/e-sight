# Proposal: split detection onto the phone, keep the Pi as the LED node

## Why

On a Pi 3B+ the whole pipeline (camera, YOLO, LEDs) is slow, and the 320 px model it can afford misses most distant pedestrians (28% recall on JAAD clips 0001-0009 vs 70% for a 640 px model, see `/analysis/missed-pedestrian/findings.md` in project files). The owner's Samsung S23+ already sits in a car mount and has an NPU that runs YOLO11n at 640 px in a few milliseconds, so moving perception to the phone should cut camera-to-LED delay from an estimated 250-500 ms to 50-100 ms and roughly double recall, while the Pi only drives the strip.

**This is a new architecture** (see `openspec/config.yaml` context). The Pi side stays in Python; a Rust rewrite has been ruled out.

## What Changes

- New Android app on the phone: camera capture, person detection on the NPU, tracking, and conversion of each tracked person to a horizontal bearing. It runs in a foreground service so it keeps working while the phone drives Android Auto with the screen off.
- New versioned detection message between phone and Pi (the "detection link"), sent over Bluetooth Low Energy in the car and over UDP on a LAN for development. Every message carries the full current scene and a time-to-live; an empty message is the heartbeat.
- The Pi runs a small LED node: receives messages, maps bearing to LED index with a per-car calibration, renders with the existing `LEDDisplay`, and turns the strip off (then shows an idle marker) when the link goes quiet.
- The PC dev simulator gains a "send" mode (video in, detections out over UDP to a real Pi or a local virtual LED node), so the protocol can be tested end to end without a car or a phone.
- The current all-on-Pi `detection.py` keeps working as a standalone mode until the phone path has passed an in-car test. **BREAKING (last step only):** after MK confirms the new setup, the Pi's camera and detection code is removed; the PC simulator keeps its detector. *(Update 2026-12-31: MK asked to remove the all-on-Pi code early, before the in-car test; done in tasks 6.1-6.3. The phone app is now also the simulator.)*

## Capabilities

### New Capabilities
- `detection-link`: the message format, rates, versioning, heartbeat/expiry rules and transports between a detector (phone or PC) and an LED node.
- `phone-detector`: what the phone app must do: capture, detect, track, compute bearings, keep running alongside Android Auto, and protect itself from overheating.

### Modified Capabilities
- `led-hud`: adds a remote-input mode (latest scene from the link replaces the shown state), bearing-to-LED calibration, and link-loss fail-safe. Existing local-mode requirements are unchanged.

## Impact

- New code: `android/` (Kotlin app, new toolchain: Android Studio/Gradle, LiteRT or Qualcomm QNN runtime), `code/led_node.py` and `code/link/` (protocol, UDP and BLE transports) on the Pi, a send mode in `code/dev/`.
- New Pi dependency: a BLE GATT server library on BlueZ (for example `bless` or `dbus-next`); must stay optional so `--test` works on any PC.
- `config.yaml` gains `link` and `calibration` sections (and `create_default_config()` with it); `e-sight.service` can start the LED node instead of `detection.py`.
- Docs: README/SETUP get a phone + Pi setup section; AGENTS.md layout and "Work in flight" updated.
- Hardware: the Pi no longer needs a camera in this mode. Nothing has been run on a real Pi or phone yet.

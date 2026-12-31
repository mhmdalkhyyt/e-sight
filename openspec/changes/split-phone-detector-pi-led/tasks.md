# Tasks

Riskiest unknowns come first: groups 1 and 2 are throw-away spikes that decide whether the rest is worth building.

## 1. Spike S1: phone feasibility (no LEDs)

- [ ] 1.1 Build a minimal Android app (Kotlin, CameraX) with a `camera` foreground service that runs YOLO11n INT8 640 on the S23+ NPU (try LiteRT + Qualcomm delegate and QNN) and shows boxes, FPS and per-stage timings; verify it builds and runs on the S23+
- [ ] 1.2 In the car with the CarTablet on Android Auto and the phone screen off, run the app for 60 minutes while charging; verify detection never stops, and log FPS, inference ms and thermal status every 10 s
- [ ] 1.3 Measure glass-to-box delay (film a blinking LED and the app's overlay with a second camera at 240 fps); record the result in `analysis/` in project files
- [ ] 1.4 Record 10 minutes of driving from the phone mount and run the JAAD-style recall eval on it on the PC; verify recall at least matches the 640 px x86 numbers
- [ ] 1.5 Go/no-go note: write results and the decision into design.md (Performance and Risks sections)

## 2. Spike S2: phone to Pi link

- [ ] 2.1 Minimal BLE GATT server on the Pi 3B+ (Python, BlueZ) that timestamps writes; verify it advertises and the phone can connect
- [ ] 2.2 Phone writes 46-byte messages at 30 Hz for 30 minutes with Android Auto active; verify and record one-way delay (round-trip/2 via notify echo) and drop rate
- [ ] 2.3 Repeat 2.2 over Wi-Fi UDP for comparison; record which transports work with MK's Android Auto setup and update design.md D4 if the choice changes

## 3. Detection-link protocol (shared)

- [ ] 3.1 Write `code/link/protocol.py` (encode/decode, version check) and `code/link/vectors.json` test vectors; verify encode/decode round-trips every vector with a small `python -m` self-test
- [ ] 3.2 Document the byte layout in `docs/detection-link.md`; verify the documented example bytes match vector 1

## 4. Pi LED node

- [ ] 4.1 Add `link` and `calibration` sections to `config.yaml` and `create_default_config()`; verify `py_compile` and that defaults match
- [ ] 4.2 Implement `code/led_node.py`: UDP transport, bearing-to-LED mapping, whole-scene replace, TTL expiry and link-loss idle marker on top of `LEDDisplay`; verify with `--test` and the simulator strip that each led-hud scenario in this change behaves as written
- [ ] 4.3 Add the BLE GATT transport (optional import, like `rpi_ws281x`); verify `--test` still runs on a PC without BlueZ
- [ ] 4.4 Add `mode.role` (`standalone` | `led_node`) to `run.sh`/`e-sight.service`, default `standalone`; update README/SETUP and AGENTS.md layout

## 5. PC simulator as a detector node

- [ ] 5.1 Add a send mode to `code/dev/simulate.py` (UDP to host:port) and a virtual LED node (HUD window listening on UDP); verify a JAAD clip lights the virtual strip through the protocol on Windows
- [ ] 5.2 Verify the same send mode drives the real Pi strip over home Wi-Fi

## 6. Phone app (production)

- [ ] 6.1 Turn the S1 app into the detector: tracker with 2-of-3 confirmation, bearing with FOV + yaw calibration screen, heartbeat and silence-when-unhealthy; verify against the phone-detector scenarios with unit tests using the shared vectors
- [ ] 6.2 Thermal governor (30 → 15 → 10 fps → road-band model) with degraded flag; verify by a heat soak run and the logged steps
- [ ] 6.3 BLE sender with auto-reconnect; verify reconnect within 3 s after the Pi reboots

## 7. In-car integration and hardware verification

- [ ] 7.1 Calibrate bearing-to-LED from the driver's seat and store points on the Pi; verify a person at known positions lights the LED in line with them from the driver's eye
- [ ] 7.2 Measure end-to-end camera-to-LED delay on the real Pi 3B+ and S23+ (same method as 1.3); record in design.md Performance on Pi 3B+
- [ ] 7.3 Pull the phone's app, then the Pi's Bluetooth, during a drive; verify the strip blanks within `link.timeout` and the idle marker shows
- [ ] 7.4 Decide with MK whether `led_node` becomes the service default and whether standalone mode stays as a fallback

## Workflow follow-up

- Review this proposal with MK before any implementation; spikes 1 and 2 may change D4/D6.
- Archive the change after task 7 passes and update AGENTS.md "Work in flight".

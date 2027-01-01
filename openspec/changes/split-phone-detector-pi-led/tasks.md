# Tasks

Six steps, done in order. Each step ends with something MK can try and a result that decides whether we go on. The all-on-Pi code was to keep working until step 6; MK asked on 2026-12-31 to remove it early (6.1-6.3). Steps 1 and 2 are small, throw-away tests that tell us whether the rest is worth building. After step 2, the message format is fixed, so steps 3 and 4 can run side by side.

## 1. Test the phone (throw-away app, no LEDs)

Delivers: a minimal Android test app that shows live detections, FPS, delay and phone temperature.
MK tests: drives for an hour with the phone in its mount, charging, wireless Android Auto on and the screen off.
Go on when: detection never stops, the phone does not throttle below 10 FPS, and camera-to-box delay is under 100 ms. If not, rethink before building more.

- [ ] 1.1 Build the test app (Kotlin, CameraX) with a `camera` foreground service running YOLO11n INT8 640 on the S23+ NPU (try LiteRT + Qualcomm delegate and QNN), showing boxes, FPS and per-stage timings; verify it installs and runs on the S23+
- [ ] 1.2 Log FPS, inference ms and thermal status every 10 s to a file the app can share; verify the log after a 5-minute desk run
- [ ] 1.3 MK's 60-minute drive with Android Auto on and the screen off; verify from the log that detection never stopped and record FPS and temperature over time in project files under `analysis/`
- [ ] 1.4 Measure camera-to-box delay (film a blinking LED and the app overlay with a second camera at 240 fps); record the number
- [ ] 1.5 Record 10 minutes of driving from the mount and run the recall eval on the PC; verify recall is close to the 640 px x86 numbers
- [ ] 1.6 Write the go/no-go result into design.md (Performance and Risks)

## 2. Test the link (phone to Pi, dummy messages)

Delivers: a tiny Bluetooth Low Energy receiver on the Pi that timestamps messages, and a send screen in the test app.
MK tests: the phone sends dummy messages to the Pi in the car for 30 minutes with wireless Android Auto on.
Go on when: one-way delay is under 40 ms and fewer than 1% of messages are lost. If not, switch to Wi-Fi or a cable and update design.md D4.

- [ ] 2.1 Minimal BLE GATT server on the Pi 3B+ (Python, BlueZ) that echoes and timestamps writes; verify the phone connects and the Pi logs arrivals
- [ ] 2.2 Phone sends 46-byte messages at 30 Hz with Android Auto on; verify and record delay (round trip / 2) and loss rate
- [ ] 2.3 Repeat over Wi-Fi UDP for comparison; record which transport works alongside MK's wireless Android Auto (answered 2026-12-31) and fix the choice in design.md D4
- [x] 2.4 Freeze the message format: write `code/link/protocol.py` (encode/decode, version check) and `code/link/vectors.json` test vectors, document the bytes in `docs/detection-link.md`; verify every vector round-trips (written early, 2026-12-31, agreed with the phone test app; revisit only if 2.2 shows a problem)

## 3. Build the Pi side (LED node)

Delivers: `code/led_node.py` that receives messages, maps direction to an LED, lights the strip with the existing `LEDDisplay`, and goes dark when messages stop. The PC simulator gets a mode that sends the same messages.
MK tests: plays JAAD clips on the PC and watches them light the real strip on the desk over Wi-Fi; unplugs the PC and sees the strip go dark.
Go on when: the strip follows the clips and blanks within half a second of the sender stopping.

- [x] 3.1 Add `link` and `calibration` sections to `config.yaml` and `create_default_config()`; verify `py_compile` and that defaults match (also `mode.role` and `colors.idle`; `load_config` now fills missing keys from the defaults, which moved to `esight_config.py`)
- [x] 3.2 Implement the LED node with UDP: direction-to-LED mapping, whole-scene replace, time-to-live expiry and the idle marker; verify each led-hud scenario in this change with `--test` (`test_led_node.py`, run on Linux x86)
- [x] 3.3 Add the BLE receiver from step 2 as an optional transport; verify `--test` still runs on a PC without BlueZ (`link/ble.py` with `bless`; not yet run on a Pi with BlueZ)
- [ ] 3.4 Add a send mode and a virtual LED node to `code/dev/`; verify a JAAD clip lights the virtual strip on Windows and the real strip over home Wi-Fi (code done: `--send`, and `led_node.py --test` is the virtual node; verified on Linux only, waiting for MK's Windows and real-strip run)
- [x] 3.5 Add `mode.role` (`standalone` | `led_node`) to `run.sh` / `e-sight.service`, default `standalone`; update README, SETUP and AGENTS.md (through `esight.py`)
- [x] 3.7 Crash-safe log on the Pi (`esight_log.py`, both modes) and `logdump.py` to bundle logs + system info; verify rotation stays bounded and a Python crash and a segfault both leave a trace (MK asked 2026-12-31; checked on Linux x86, not yet on a Pi)
- [x] 3.8 Pi status report for the phone's connection debug screen (status message once a second over BLE/UDP, HUD line in the simulator; MK asked 2026-12-31, format agreed with the phone app thread; checked on Linux x86)
- [ ] 3.6 Measure CPU and RAM of the LED node on the real Pi 3B+; record in design.md

## 4. Build the real phone app

Delivers: the test app turned into the detector: tracking, direction in degrees, a calibration screen, heat protection and Bluetooth sending with auto-reconnect.
MK tests: at the desk the phone drives the real strip; walks across the room in front of the phone and sees the LED follow.
Go on when: the LED follows a walking person without flicker, and the strip blanks when the app is closed.

- [ ] 4.1 Tracker with 2-of-3 frame confirmation and direction from camera field of view + yaw; verify with unit tests using the shared vectors
- [ ] 4.2 Heartbeat and stop-sending-when-unhealthy; verify the Pi blanks when the camera is covered by another app
- [ ] 4.3 Heat governor (30 → 15 → 10 fps → road-band model) with the degraded flag; verify by a heat-soak run and the logged steps
- [ ] 4.4 BLE sender with auto-reconnect; verify reconnect within 3 s after the Pi reboots

## 5. Put them together in the car

Delivers: calibrated phone + Pi + strip in the car.
MK tests: calibration from the driver's seat, then parked with a person walking past, then a quiet road.
Go on when: the lit LED lines up with the person from the driver's eye, end-to-end delay is under 100 ms, and pulling the phone app or the Pi's Bluetooth blanks the strip.

- [ ] 5.1 Calibrate direction-to-LED points from the driver's seat and store them on the Pi; verify a person at known positions lights the matching LED
- [ ] 5.2 Measure camera-to-LED delay on the real Pi 3B+ and S23+ (method from 1.4); record in design.md Performance on Pi 3B+
- [ ] 5.3 Kill the phone app, then the Pi's Bluetooth, while parked; verify the strip blanks within `link.timeout` and the idle marker shows
- [ ] 5.4 Quiet-road drive; MK notes misses and false alarms; record them in project files

## 6. Clean up

Delivers: the Pi runs only the LED node; old camera and detection code removed.
MK tests: a normal drive after the cleanup.
Go on when: MK confirms the new setup has replaced the old one.

- [x] 6.1 Make the service start the LED node only (`esight.py` no longer has `mode.role`); verify the Pi boots straight into it (started early on 2026-12-31 at MK's request, before the in-car test; checked on Linux x86, not yet on a Pi)
- [x] 6.2 Remove the camera, detector and model files from the Pi install (`camera.py`, `detector.py`, models, ncnn from `requirements.txt`), keeping what the PC simulator still needs under `code/dev/`; verify `py_compile` and the simulator still run (done: `detection.py`, `camera.py`, `test.sh`, the TorchScript model, Docker, notebooks and leftovers removed; `detector.py`, `detection_rules.py` and the 320 model moved to `code/dev/`; py_compile, `test_led_node` and a `simulate.py --send` round trip into `led_node.py --test` pass on Linux x86)
- [x] 6.3 Update README, SETUP, AGENTS.md and the specs (remove person-detection requirements that no longer apply on the Pi); project history in `docs/HISTORY.md`
- [ ] 6.4 Remove the Python simulator's detection parts (`code/dev/detector.py`, `detection_rules.py`, the 320 model, `SIM_DEFAULTS`, ncnn/ultralytics in `requirements-dev.txt`) once the shared Kotlin decision code and its windowless PC test runner work; the phone app is the simulator (MK, 2026-12-31)

## Workflow follow-up

- Archive the change after step 6 and update AGENTS.md "Work in flight".

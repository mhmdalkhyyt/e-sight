# Design: phone detects, Pi lights the LEDs

## Context

See proposal.md for why. What exists today on master:

- `code/detection.py` runs everything on the Pi: `camera.py` (newest-frame reader), `detector.py` (NCNN YOLO11n at 320 px, no PyTorch), filters, `led_index_for()` (linear centre-x to LED index) and `led_display.py` (`LEDDisplay`: each index stays lit `led.duration` after it was last seen, render thread, exits after repeated strip failures).
- `code/dev/` is the PC simulator: video file in, detector on the PC, LED HUD drawn over the video.
- Hardware in the car: Samsung S23+ (Snapdragon 8 Gen 2, Hexagon NPU) in a windscreen/dash mount, Pi 3B+ with a 60-LED WS281x strip, and a CarTablet Pro Max that the phone drives through Android Auto. The CarTablet's own camera can't practically be used (project memory, `cartablet-camera.md`).

Numbers below marked *estimate* are not measured. The phone figures come from vendor benchmarks (Qualcomm AI Hub lists YOLO11n INT8 640 at about 1.8 ms on the S23 NPU); the recall figures were measured on x86 with JAAD clips.

## Goals / Non-Goals

**Goals**
- Lowest camera-to-LED delay we can get with the hardware MK already owns.
- Run the 640 px (or road-band) model that actually finds distant pedestrians.
- The strip never keeps showing a pedestrian after the phone, app or link has stopped.
- Every part testable on the Windows PC without a car.

**Non-Goals**
- Using the CarTablet's camera or running code on it.
- Cloud processing, accounts, or anything that needs mobile data.
- iPhone support.
- A Rust rewrite (ruled out by MK on 2026-12-31). Both nodes use their platform's usual language: Kotlin on the phone, Python on the Pi.
- Removing the standalone all-on-Pi mode.

## Architecture at a glance

```mermaid
flowchart LR
  subgraph Phone["Samsung S23+ (Android app, one process)"]
    CAM[Capture<br/>Camera2/CameraX, 720p, 15-30 fps] --> PRE[Pre-process<br/>road-band crop + resize, GPU]
    PRE --> DET[Detect<br/>YOLO11n INT8 on NPU]
    DET --> TRK[Track + filter<br/>IoU tracker, 3-frame confirm]
    TRK --> BRG[Bearing<br/>pixel x to degrees, camera calibration]
    BRG --> TX[Link sender<br/>BLE write / UDP]
    GOV[Thermal + health governor] -.adjusts fps / model.-> CAM
    GOV -.-> DET
  end
  subgraph Pi["Raspberry Pi 3B+ (LED node, one process)"]
    RX[Link receiver<br/>BLE GATT server / UDP] --> WD[Watchdog<br/>TTL + heartbeat]
    WD --> MAP[Bearing to LED<br/>strip calibration]
    MAP --> REN[Render<br/>LEDDisplay, brightness]
    REN --> STRIP[(WS281x strip)]
  end
  subgraph PC["Windows PC (development only)"]
    VID[Video file] --> SIM[Simulator detector] --> UTX[UDP sender]
    VLED[Virtual LED node<br/>HUD window]
  end
  TX -- "detection message ~10-40 bytes" --> RX
  UTX -. "same message, UDP" .-> RX
  UTX -.-> VLED
```

## Decisions

### D1. Two nodes with clear internal services, not deployed microservices

MK asked for a microservice architecture. The boundaries in the diagram are the right *services*: Capture, Detect, Track, Bearing, Link, Watchdog, Map, Render, Governor. But with two devices and one message type, running them as separate processes with a message broker (MQTT, ZeroMQ, Docker containers) would add 1-5 ms per hop, tens of MB of RAM on a 1 GB Pi, more things that can crash, and a broker that is itself a single point of failure. Docker was already dropped on the 3B+ for this reason (`DOCKER_DEPRECATED.md`).

So: **one app on the phone and one daemon on the Pi, each built from those services as modules with narrow interfaces, plus one versioned wire contract between them** (`detection-link` spec). This keeps the useful parts of microservices (independent deploys per device, swappable implementations, a contract you can test against) without their cost. Any service can later be split into its own process if a real need appears; the contract doesn't change.

*Alternatives:* MQTT broker on the Pi (adds a broker hop and a dependency for one topic); gRPC (needs HTTP/2 and Wi-Fi, too heavy for BLE).

### D2. Where each computation runs

| Service | Runs on | Why there | Cost there (*estimate*) |
|---|---|---|---|
| Capture | Phone | Best camera, already mounted, ISP does exposure/HDR in hardware | ISP, ~0 CPU |
| Pre-process (crop road band, resize, to tensor) | Phone GPU | Avoids copying full frames to CPU | <2 ms |
| Detect (YOLO11n INT8 640 or 640x192 band) | Phone NPU | 10-50x faster than the Pi's CPU at lower power than phone CPU/GPU | 2-6 ms |
| Track + confirm + filters | Phone CPU | Needs boxes, tiny work, keeps the message small and stable | <1 ms |
| Bearing (pixel to degrees using camera FOV and yaw) | Phone | Depends on the camera and how it is mounted | ~0 |
| Link | Phone → Pi | Only a few bytes per frame | 10-30 ms over BLE |
| Watchdog / fail-safe | Pi (authoritative), phone (stops sending when unhealthy) | The Pi owns the LEDs, so it must decide on its own when to blank them | ~0 |
| Bearing to LED index (strip calibration) | Pi | Depends on where the strip is in the car, not on the phone | ~0 |
| Render (pattern, colours, brightness, fade) | Pi | Owns GPIO/DMA; `LEDDisplay` already does this | <1% of a core |
| Thermal/health governor | Phone | Only the phone heats up | ~0 |

The split point is "after tracking, in degrees": the phone sends *where* people are relative to the car, the Pi decides *which LED* that is. Then a new phone mount only needs phone recalibration, and a new strip only needs Pi recalibration.

### D3. Offloading to other devices: not worth it

MK asked whether more devices could share the work. Honest answer: **no, everything in perception should stay on the phone.** Checked each candidate:

| Candidate | Could it help? | Verdict |
|---|---|---|
| Pi 3B+ CPU (help with inference) | It is ~50x slower than the S23+ NPU; sending frames to it costs more than the whole phone inference | No |
| Pi + AI HAT/Hailo or AI Camera | Only useful for a Pi-only fallback; adds cost and a second camera | Not now; keep as fallback option |
| CarTablet | Closed system, weak CPU, no SDK (researched earlier) | No |
| Cloud / home PC | Adds 50-300 ms of mobile network delay, fails in tunnels and dead zones, sends video of the street off the car | No, unsafe for a driver aid |
| Phone GPU next to NPU (run two models) | Possible later for a second model (for example cyclists or a far-range crop); costs heat | Later, only if heat allows |

The one useful kind of offloading goes the other way: the Pi takes the tasks that should *not* depend on the phone being healthy, namely the watchdog, LED mapping and brightness. A light sensor on the Pi for automatic night/day brightness would fit there too (optional, later).

### D4. Link: BLE in the car, UDP for development

How the phone and Pi talk while Android Auto is running decides this. Wireless Android Auto keeps the phone's Wi-Fi joined to the head unit's own access point and uses Bluetooth Classic for calls. That leaves:

| Option | Delay (*estimate*) | Works alongside wireless Android Auto? | Notes |
|---|---|---|---|
| **BLE GATT, phone central writes to Pi peripheral** | 10-30 ms (7.5-15 ms connection interval) | Yes, BLE runs beside Bluetooth Classic | Pi 3B+ has BLE 4.2 built in; no setup per drive; message fits one packet |
| Wi-Fi: Pi joins phone hotspot / phone joins Pi AP | 5-20 ms | Risky: hotspot and wireless AA both want the Wi-Fi radio; dual-Wi-Fi support varies | Good if MK uses wired Android Auto |
| USB tethering (phone as USB network to Pi) | 1-5 ms | Only if Android Auto is wireless; Pi 3B+ USB can't charge the phone properly | Extra cable, which MK wants to avoid |
| UDP on home Wi-Fi/LAN | 2-10 ms | n/a | Development: PC simulator or phone at the desk to a real Pi |

**Decision:** BLE is the in-car transport, UDP is the development transport, and both carry the identical message so code above the transport doesn't care. Step 2 (tasks.md) measures BLE latency and drop rate with Android Auto active before anything else is built on it. If BLE fails that test, fall back to Wi-Fi with wired Android Auto.

Message (details in `specs/detection-link/spec.md`): version, sequence number, time-to-live, then up to 8 targets of (track id, bearing in 0.1°, angular width, confidence, flags). That's 6 + 5×N bytes, at most 46 bytes, sent every processed frame (15-30 Hz) and at least 5 Hz when empty as a heartbeat.

### D5. Fail-safe when the link drops

The Pi never shows a target longer than the message's TTL (default 300 ms) after the message that contained it, and it treats each message as the *whole* current scene, so a person who disappears from one message is gone from the strip at once (with a short configurable fade, default 0). If no message at all arrives for `link.timeout` (default 500 ms), the strip goes dark and, after `link.idle_after` (default 2 s), shows a single dim marker LED at one end so the driver can tell "no pedestrians" from "system not running". The phone side stops sending (rather than sending stale data) when the camera stalls, the model errors, or the governor pauses detection, so silence always means "don't trust me".

### D6. Android: running beside Android Auto, and heat

- **Background:** the app runs detection in a foreground service of type `camera`. Android only lets that service use the camera if it was started while the app was visible, so the user opens the app once per drive (or taps its notification); after that the phone can show Android Auto or turn the screen off. Whether Samsung's battery manager or Android Auto interrupt the camera is the biggest unknown and is step 1 in tasks.md.
- **Heat:** S23+ in a sunny windscreen mount while charging and running Android Auto is the realistic worst case. Mitigations, in order: run the NPU in INT8 (lowest energy per frame); capture at 720p, not 4K; detect at 15 fps unless the car is moving fast; use the road-band model (half the work of full 640); a governor reads Android's thermal headroom and steps down 30 → 15 → 10 fps, then to the smaller model, and tells the Pi through a flag so the marker LED can show "degraded". Physical: mount out of direct sun, slower charging (15 W) if possible.
- **Camera view:** the phone's main camera needs an unobstructed view of the road; the app shows a preview with the road-band guide for setup, and stores camera yaw and horizontal field of view for bearings.

### D7. PC simulator in this design

The simulator becomes the reference "detector node" for development:

- `send` mode: video file → existing PC detector → detection messages over UDP to a Pi's IP, so the real strip can be tested at the desk with JAAD clips.
- Virtual LED node: the same LED node code with the existing `VirtualStrip`/HUD output, listening on UDP, so the whole chain runs on one Windows PC.
- Protocol test vectors (example messages and expected LED states) shared by the Python code and the Android app's unit tests.

### D8. Languages

Kotlin on the phone, because the NPU runtimes (Qualcomm QNN, LiteRT) and CameraX are Android-native, and inference speed comes from the NPU rather than the language. Python on the Pi: the LED node is a small daemon (receive, map, render) that reuses `LEDDisplay` and shares the protocol code with the PC simulator. What stays compatible: config.yaml, `LEDDisplay` behaviour, the simulator, and the standalone Pi mode.

### D9. Calibration

- Phone: camera horizontal FOV (read from Camera2 characteristics) and yaw offset (set once by pointing at a known straight-ahead object). Bearing = atan of normalized x times FOV, minus yaw.
- Pi: a list of (bearing, LED index) points measured from the driver's seat, interpolated linearly; default is a straight line across the configured FOV so it works before calibration. This replaces `led_index_for()` in remote mode.

## Performance on Pi 3B+

Estimates, not measured. LED node only, no camera or model on the Pi:

| | All on Pi today (estimate from analysis) | LED node (estimate) |
|---|---|---|
| CPU | 3-4 cores busy, 2-4 FPS at 320 px | <5% of one core (20-30 messages/s, 60-LED frame ~2 ms DMA) |
| RAM | ~155 MB (ncnn process) | ~30-40 MB Python incl. BlueZ D-Bus client |
| Camera-to-LED delay | ~250-500 ms | 50-100 ms total: phone capture 30-50, detect 2-6, track <1, BLE 10-30, render <5 |
| Recall on JAAD 0001-0009 | 28% (n320) | 64-70% (n640 band / full, measured on x86) |

How they were obtained: Pi figures from `/analysis/pi3b-bottlenecks.md` and x86 ratios; phone inference from Qualcomm AI Hub; BLE from the connection-interval minimum. Steps 1, 2 and 5 in tasks.md replace these with measurements.

## Risks / Trade-offs

- [Android Auto or Samsung power management stops the camera with the screen off] → Step 1 first; fallback is keeping the app's screen on in split view, or wired Android Auto.
- [BLE delay or drops while Android Auto streams] → Step 2 measures; fallback Wi-Fi/USB with wired Android Auto.
- [Phone overheats in summer] → governor + road-band model + 15 fps; step 1 includes a 60-minute drive while charging.
- [Phone mount view is poor or moves] → preview guide and yaw recalibration; recall is re-checked with recorded drives.
- [Two devices means two things to start] → Pi starts with ignition via systemd and waits; phone app can auto-start its service when it connects to the Pi over BLE (needs the user to have opened it once since boot).
- [Two codebases (Kotlin + Python)] → keep the contract small and tested with shared vectors; all smarts on one side (phone), Pi stays dumb.
- [Phone camera is a different lens than the dataset] → keep the PC simulator and JAAD eval as the regression test; add phone-recorded clips.

## Migration Plan

Six steps, detailed in tasks.md: (1) test the phone, (2) test the link and freeze the message format, (3) build the Pi LED node, (4) build the real phone app, (5) integrate in the car, (6) clean up. Steps 3 and 4 can run in parallel once step 2 fixes the format.

- Until step 6 the LED node lives beside `detection.py`; `mode.role` (`standalone` | `led_node`) picks one, default `standalone`. Rollback is setting the key back.
- In step 6, after MK confirms the new setup in the car, the service default becomes `led_node` and the Pi's camera and detection code is removed. The PC simulator keeps its detector.
- Update 2026-12-31: MK moved away from the all-on-Pi idea before the in-car test and asked to remove it now. `mode.role` and the standalone mode are gone; rollback is checking out commit `23a919c`. The phone app is the simulator from now on; the PC keeps only a windowless test runner over the shared Kotlin decision code, and the Python simulator's detection parts go after that (task 6.4).

## Open Questions

- ~~Does MK use wireless or wired Android Auto with the CarTablet?~~ Answered 2026-12-31: **wireless**, through the CarTablet. The phone's Wi-Fi is taken by the projection and Bluetooth is shared with the car audio, so BLE stays the in-car transport; the Wi-Fi fallback is unlikely to work, USB tethering is the remaining fallback. The car tests (steps 1 and 2) run with wireless Android Auto active, and the phone test app logs Wi-Fi, Bluetooth audio and car-mode state.
- Which Android runtime gives the best NPU path on the S23+: LiteRT with the Qualcomm delegate, or QNN directly? Answered by step 1; the app's Detect service hides the choice.

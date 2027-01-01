# E-sight 🚗💡

**A pedestrian-spotting LED heads-up display for the car**

A phone in the car mount watches the road with its camera and an AI person detector. For each relevant pedestrian it sends the direction to a Raspberry Pi, which lights the matching LED on a 60-LED strip along the dashboard. The driver sees roughly where a person is without looking at a screen.

> E-sight started in December 2024 as an all-on-Raspberry-Pi prototype (camera and detection on the Pi). That design was dropped at the end of 2026 because the Pi can't run a model big enough to see small pedestrians. [docs/HISTORY.md](docs/HISTORY.md) tells the story, with what was measured and why.

---

## How it works

```
 Phone (Kotlin app)                       Raspberry Pi 3B+ (code/)            Dashboard
 camera → YOLO11n 640 on the NPU   BLE    led_node.py: direction → LED,      60-LED WS281x
 → pick people → direction  ───────────▶  fail-safe timeouts, crash log ───▶ strip
```

- **Phone app**: detection, tracking and directions. Also the simulator: it can play video clips instead of the camera. Lives in `spikes/phone-probe/` (in development).
- **Detection link**: a small binary message over Bluetooth Low Energy in the car, or UDP on the desk. Format: [docs/detection-link.md](docs/detection-link.md).
- **Pi (LED node)**: turns directions into LEDs with a calibration, keeps the strip dark when messages stop, and keeps a crash-safe log. No camera or AI model runs on the Pi.

The plan and its steps are in the OpenSpec change [`openspec/changes/split-phone-detector-pi-led/`](openspec/changes/split-phone-detector-pi-led/).

---

## Quick start on the Pi

```bash
git clone https://github.com/mhmdalkhyyt/e-sight.git
cd e-sight/code
chmod +x install.sh && ./install.sh   # venv, PyYAML, optional LED driver + Bluetooth, optional service
sudo ./run.sh                         # start the LED node with the real strip
```

📚 **[Full setup guide](SETUP.md)**: wiring, configuration, calibration, logs and troubleshooting.

### Try it without hardware

```bash
cd code
python3 led_node.py --test --debug        # LED node with the strip drawn in the console
python3 -m unittest test_led_node -v      # message format and fail-safe checks
```

### Feed it from a PC with a video

The windowless Kotlin PC runner puts video clips through the phone app's shared decision core (`kotlin/core`) and can send detections to the LED node over UDP:

```powershell
cd code
.\dev\clips.cmd dev\videos\JAAD_clips\video_0001.mp4 --with-pi   # Windows: starts led_node.py --test too
# Or separately (Linux/macOS: ./dev/clips.sh):
python3 led_node.py --test                                       # terminal 1
.\dev\clips.cmd drive.mp4 --send 127.0.0.1 --realtime            # terminal 2
```

See [code/dev/README.md](code/dev/README.md) for options and trace replay.

---

## Hardware

| Component | Specification |
|-----------|--------------|
| **Phone** | Android phone with an AI accelerator (developed on a Samsung Galaxy S23+), in a car mount |
| **Computer** | Raspberry Pi 3B+ (a Pi 4 works too; the LED driver does not support the Pi 5) |
| **LED strip** | 1 m, 60 LEDs, WS281x addressable |
| **Power** | 5 V for the Pi, separate 5 V supply for the strip |
| **Cables** | Jumper wires from GPIO 18 and GND to the strip |

---

## Configuration

`code/config.yaml` holds the Pi's settings:

```yaml
led:
  count: 60        # LEDs on the strip
  brightness: 5    # 0-255, keep low for driving at night
link:
  transport: "udp" # "ble", "usb" (USB tethering UDP), or "auto" (BLE + USB fallback) in the car
  timeout: 0.5     # strip goes dark this long after the last message
calibration:
  fov_degrees: 60.0  # uncalibrated: -30° = first LED, +30° = last LED
  points: []         # or measured [[bearing, led], ...] from the driver's seat
```

All keys are explained in [SETUP.md](SETUP.md#configuration).

---

## Project structure

```
e-sight/
├── code/                  The Pi's LED node
│   ├── esight.py          Entry point (run.sh, systemd service)
│   ├── led_node.py        Receives directions, lights the strip, fail-safe
│   ├── link/              Message format, UDP/USB, Bluetooth, and auto multi-transport receivers
│   ├── led_display.py     Strip driver and render thread
│   ├── esight_log.py      Crash-safe rotating log; logdump.py bundles it
│   ├── config.yaml        Settings
│   └── dev/               PC clip runner launchers (clips.cmd / clips.sh) for kotlin/sim
├── spikes/phone-probe/    Phone app (in development)
├── openspec/              Specs and the change plan
├── docs/                  HISTORY.md, detection-link.md
├── README.md, SETUP.md
└── AGENTS.md              Guide for AI coding agents
```

None of the Pi code has run on a real Pi yet; see the open tasks in the OpenSpec change.

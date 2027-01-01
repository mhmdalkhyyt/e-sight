# E-sight Setup Guide

How to set up the Raspberry Pi as the LED node: it receives pedestrian directions from the phone and lights the dashboard strip. No camera or AI model runs on the Pi. For the history of the project (it used to run everything on the Pi), see [docs/HISTORY.md](docs/HISTORY.md).

## Table of Contents

1. [Hardware Requirements](#hardware-requirements)
2. [Installation](#installation)
3. [LED Strip Wiring](#led-strip-wiring)
4. [Configuration](#configuration)
5. [Usage](#usage)
6. [Logs and Crash Dumps](#logs-and-crash-dumps)
7. [Testing Individual Components](#testing-individual-components)
8. [Troubleshooting](#troubleshooting)

---

## Hardware Requirements

- **Raspberry Pi 3B+** (a Pi 4 works too). The `rpi_ws281x` LED driver does not work on a Pi 5.
- **LED strip**: WS281x addressable, 1 m, 60 LEDs, 5 V.
- **Power**: 5 V for the Pi; a separate 5 V supply for the strip is recommended for more than about 30 LEDs.
- **Jumper wires** from the Pi's GPIO to the strip.
- **Phone** running the E-sight app (in development), or a PC running the dev simulator for desk tests.

Software: Raspberry Pi OS Lite (64-bit recommended), Python 3.8 or newer, Bluetooth (BlueZ) for the in-car link.

---

## Installation

### Quick install

```bash
git clone https://github.com/mhmdalkhyyt/e-sight.git
cd e-sight/code
chmod +x install.sh
./install.sh
```

The script installs system packages, creates `venv/`, installs `requirements.txt` (only PyYAML), and asks whether to install the LED driver (`rpi-ws281x`), Bluetooth link support (BlueZ + `bless`) and the systemd service.

### Manual install

```bash
sudo apt-get update
sudo apt-get install -y python3-pip python3-venv python3-dev git
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt
sudo pip install rpi-ws281x                       # LED strip driver
sudo apt-get install -y bluez && pip install bless   # optional: Bluetooth link
chmod +x run.sh install.sh
```

---

## LED Strip Wiring

1. **Strip pads**: **5V** (power), **GND** (ground), **DIN** (data in).
2. **Connect**:
   - **LED GND** → **Pi GND** (pin 6, 9, 14, 20, 25, 30, 34 or 39)
   - **LED DIN** → **Pi GPIO 18** (pin 12)
   - **LED 5V** → **external 5 V supply** (not the Pi's 5 V for more than about 30 LEDs)

   > ⚠️ Connect the external supply's ground to the Pi's GND as well.

```
Raspberry Pi                LED Strip
┌─────────────┐            ┌──────────┐
│  GPIO 18 ───┼───────────▶│ DIN      │
│  (Pin 12)   │            │          │
│  GND     ───┼───────────▶│ GND      │
│  (Pin 6)    │            │          │
└─────────────┘            │ 5V   ────┼──── External 5V PSU
                           └──────────┘
```

---

## Configuration

Settings are in `code/config.yaml`. Keys missing from the file are filled from the built-in defaults in `esight_config.py`.

```yaml
mode:
  test: false        # true = console strip instead of the real one
  debug: false       # print every received scene

led:
  count: 60          # LEDs on the strip
  pin: 18            # GPIO pin (BCM numbering)
  brightness: 5      # 0-255, keep low for night driving
  duration: 0.5      # hold time used by the dev simulator's display
  fade_ms: 150       # a person who leaves fades out over this long (0 = off at once)

colors:
  target: [12, 24, 244]   # LED for a person, bright level ("watch out")
  seen: [4, 8, 85]        # dim level ("seen"), no neighbours
  neighbor: [0, 255, 0]   # the LEDs beside a bright target
  neighbor_dimming: 0.5
  idle: [40, 16, 0]       # dim marker when no phone is connected

link:
  transport: "udp"   # "ble" in the car
  udp_port: 5005
  ble_name: "e-sight"
  timeout: 0.5       # strip goes dark this long after the last message
  idle_after: 2.0    # then the idle marker shows on LED link.idle_led

calibration:
  fov_degrees: 60.0  # uncalibrated: -30° = LED 0, +30° = LED 59
  points: []         # or measured [[bearing, led], ...] from the driver's seat

log:
  enabled: true
  dir: "logs"        # code/logs
  max_mb: 2
  backups: 4         # at most 5 x 2 MB on the SD card
  health_interval: 30
```

- **brightness**: keep it low (5-20) so it doesn't distract at night. Test in the dark.
- **calibration.points**: sit in the driver's seat, have someone stand at a few known directions, and note which LED lines up with them. Bearings in between are interpolated.
- An old `config.yaml` from the all-on-Pi version (with `mode.role`, `camera`, `detection`, `performance` or `safety`) still loads; those keys are ignored and can be deleted.

---

## Usage

### On the Pi with the real strip

```bash
cd ~/e-sight/code
sudo ./run.sh                 # or: sudo python3 esight.py --debug
```

`sudo` is needed for GPIO. `--transport ble`, `--transport usb`, `--transport auto` (both BLE and USB/UDP), or `--port 5006` override the config for one run. For the USB cable backup, plug a USB-A to USB-C cable from the Pi 3B+ to the phone, turn on Android **USB tethering** (or set Developer Options → *Default USB configuration → USB tethering*), and choose **USB** or **Auto** under *Pi link* in the phone app; the phone finds the Pi's IP automatically over port 5005. The Bluetooth and USB cable transports have not yet been run on a real Pi.

### Without hardware

```bash
python3 led_node.py --test --debug    # strip drawn in the console, listens on UDP 5005
```

### Feeding it from a PC

On the PC, the Kotlin clip runner plays a video through the phone app's shared decision core and sends detections over UDP (see [code/dev/README.md](code/dev/README.md)):

```powershell
.\dev\clips.cmd drive.mp4 --send 192.168.1.20 --realtime   # the Pi's address on the same Wi-Fi
```

Stop the runner and the strip goes dark within `link.timeout`, then shows the idle marker.

### Start on boot

```bash
sudo cp e-sight.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable e-sight    # start on boot
sudo systemctl start e-sight     # start now
sudo systemctl status e-sight
sudo journalctl -u e-sight -f    # live output
```

The service runs `esight.py` as root from `/home/pi/e-sight/code` with the venv's Python and restarts it 10 s after a failure.

---

## Logs and Crash Dumps

The LED node writes `code/logs/esight.log` (at most 5 files of 2 MB, set in the `log` section). Each line starts with UTC time and `mono=` seconds since boot, because the Pi has no clock battery and its time can be wrong in the car. The log is written to the SD card at least every second, so a crash or a power cut loses at most about a second. Python errors are logged with their traceback, native crashes go to `crash.log`, and every 30 s a health line records temperature, undervoltage (`throttled=`), memory and the link counters.

After a crash, collect everything in one file:

```bash
cd ~/e-sight/code
sudo python3 logdump.py            # writes esight-logs-<host>-<time>.tar.gz here
scp pi@<pi-ip>:e-sight/code/esight-logs-*.tar.gz .   # from the PC
```

`--out /boot/firmware` (or `/boot` on older Raspberry Pi OS) puts the file on the SD card's boot partition, which a Windows PC can read directly.

---

## Testing Individual Components

```bash
sudo python3 interface.py 30 2   # light LED 30 for 2 seconds (wiring check)
sudo python3 interface.py 0 1    # left end
sudo python3 interface.py 59 1   # right end
python3 led_simulator.py         # console strip self-test
python3 -m unittest test_led_node -v   # message format and fail-safe rules
python3 -m link.protocol         # shared test vectors
```

---

## Troubleshooting

**LEDs don't light up**
- Check the GND and DIN wiring, and that the strip has power.
- Make sure nothing else uses GPIO 18 (the analogue audio driver can clash).
- Run with `sudo`.
- Test with `sudo python3 interface.py 30 2`.

**LEDs flicker or show wrong colours**
- Use an external 5 V supply and a common ground.
- Check that the strip is WS281x compatible.
- Lower the brightness.

**The strip stays dark although the phone/simulator is sending**
- Run `sudo python3 esight.py --debug` and look for "Detector connected".
- UDP: check the Pi's IP address and that both are on the same network; Windows may ask to let Python through the firewall.
- Look at `code/logs/esight.log` for version mismatch or lost messages.

**"ModuleNotFoundError"**
- Activate the venv: `source venv/bin/activate`, then `pip install -r requirements.txt`.

**"Permission denied" on GPIO**
- Run with `sudo`.

**Undervoltage or heat**
- `vcgencmd get_throttled` should print `throttled=0x0`. Use a proper 5 V supply; the health line in the log records this over time.

When asking for help, attach the file from `sudo python3 logdump.py`.

# Design: USB cable link and automatic Bluetooth fallback

## Decisions

1. **USB tethering (RNDIS/NCM) + UDP, not AOA or serial.** The Raspberry Pi 3B+ only has USB-A host ports (no USB-C gadget port). When a Samsung S23+ is plugged in with USB tethering enabled (configurable once via Android Developer Options → *Default USB configuration → USB tethering*), Raspberry Pi OS brings up `usb0` automatically using built-in `rndis_host` / `cdc_ncm` drivers with zero new packages. Reusing UDP (`code/link/udp.py`) keeps the Pi lightweight and uses the exact same scene, echo, and 1 Hz status bytes.
2. **Zero-config discovery on the same UDP port (`5005`).** Android randomizes USB tethering subnets across reconnects. While disconnected, `UsbLink` broadcasts a 4-byte `ESIG` ping every 500 ms to the USB interface's subnet broadcast address (`InterfaceAddress.broadcast`) on port `5005`. `UdpReceiver` intercepts `b"ESIG"` before `LEDNode.handle` (so `invalid` counters stay 0 and LEDs are untouched) and immediately replies with the latest 28-byte Pi status packet (or `b"ESIG"` if no status has been produced yet). When `UsbLink` receives a reply from `piAddr`, it locks onto `piAddr:5005` for unicast scene messages.
3. **Bind `0.0.0.0` at startup so cable order doesn't matter.** In `usb` and `auto` modes, `UdpReceiver` binds `0.0.0.0:<udp_port>` at Pi boot—before the phone is plugged in—so `led_node.py` never fails when `usb0` does not exist yet and starts receiving the moment the cable is connected.
4. **Continuous sequence numbers across BLE ↔ USB handovers.** `AutoLink` owns a single 16-bit `seq` counter shared by `BleLink` and `UsbLink`. When the phone switches from BLE (`seq 410`) to USB (`seq 411`), `LEDNode` sees `411 > 410` and accepts it immediately with zero LED blackout or stale drops.
5. **Calm, sticky fallback policy (`AutoLinkPolicy`).** In `Auto` mode, both BLE (primary) and USB (standby discovery) run. Failover BLE → USB triggers when USB is `"connected"` AND any of:
   - BLE is not `"connected"` for `>= 2000 ms`, OR
   - BLE window RTT p95 `> 80 ms` for 2 consecutive 1 s evaluations, OR
   - BLE window loss `>= 5%` (with at least 10 messages sent in that window) for 2 consecutive 1 s evaluations.
   Once on USB, `AutoLink` stays on USB while USB remains healthy (avoiding radio flapping in the car) and fails back to BLE immediately if USB disconnects and BLE is connected.
6. **Pi `auto` mode degrades cleanly.** `MultiReceiver` opens UDP/USB and attempts to open BLE (`BleReceiver`). If `bless` or BlueZ is missing, it logs a warning and continues serving UDP/USB so `--transport auto --test` works on any PC.

## Performance on Pi 3B+

- **CPU:** *Estimated* < 1% of one Cortex-A53 core for 30 msg/s UDP datagrams (46 bytes each) on `usb0` plus 1 Hz status replies; negligible compared to BLE GATT over D-Bus/BlueZ. In `auto` mode, `MultiReceiver` polls UDP and the BLE queue on a single lightweight loop (20 ms sleep) with no extra busy-wait threads.
- **RAM:** *Estimated* < 1 MB additional Python heap for `MultiReceiver` and one UDP socket; zero native dependencies added (`requirements.txt` remains PyYAML-only).
- **Latency:** *Estimated* < 2 ms round-trip over USB Ethernet (vs 15–60 ms target on BLE).
- **Verification note:** Not yet measured on a real Raspberry Pi 3B+; verified via loopback UDP and mock BLE unit tests on a Windows PC.

## Debug logging

- **Phone events log (`probe_*_events.txt`):** Logs configured `linkMode` at start; `Radios:` line adds `usb_tether=true/false` (+ interface name); `UsbLink` logs interface up/down, discovered Pi IP (`USB found Pi at <ip>, link seq=<seq>`), and disconnect reason; `AutoLink` logs every transport switch with exact reason, metrics, and `link seq=` (e.g. `Link fallback BLE -> USB: ble_rtt95=112.4ms > 80ms, link seq=1420`). Periodic 30 s line includes `mode=`, `active=`, `seq=`, `fb=`.
- **Phone trace (`esight-trace v1`), CSV, and reports:** `run` line records `link_mode`; 1 Hz `s` line adds `link_tx` (`off`/`ble`/`usb`) and `link_fb` (fallback count); CSV appends `link_mode,link_transport,link_fallbacks`; `report.json` includes `link.mode`, `link.transport`, `link.fallbacks`, `link.fallback_reason`, `link.peer`. All live in the existing log directory and are bundled by **Save/Share log dump** and `phone-sync.cmd`.
- **Pi log (`code/logs/esight.log`, collected by `logdump.py`):** Logs startup transport(s), logs transport switches once per switch (`Link transport -> usb (seq 142)`), and adds `tx=<active>` to the 30 s health line (never prints per packet unless `--debug`).
- **How a failure is found from the logs:**
  - *Cable unplugged or USB tethering off:* Phone `Radios:` shows `usb_tether=false` and `UsbLink` state is `waiting for USB tethering`.
  - *Tethering on, Pi unreachable (wrong port/firewall/Pi not running):* Phone `Radios:` shows `usb_tether=true (rndis0)`, `UsbLink` stays in `searching USB Pi` with `sent=0`, and Pi `esight.log` shows no `Detector connected` line.
  - *BLE degraded next to wireless Android Auto:* Phone events show `Link fallback BLE -> USB` with exact `rtt95` / `lost` / `ble_down` trigger and `seq`; Pi `esight.log` shows `Link transport -> usb` at the matching `seq` with no `No messages for 0.5 s` timeout gap.

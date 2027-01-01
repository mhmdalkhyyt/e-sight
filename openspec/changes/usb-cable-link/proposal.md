# Proposal: USB cable link and automatic Bluetooth fallback

## Why

In the car, the phone (Samsung S23+) runs wireless Android Auto (CarTablet Pro Max), which uses Wi-Fi and shares Bluetooth with car audio. Bluetooth LE to the Raspberry Pi 3B+ has not yet been road-tested alongside wireless Android Auto and may suffer high round-trip delay or dropouts. A plain USB-A to USB-C cable from the Pi 3B+ to the phone gives a wired backup path that completely avoids radio contention.

## What Changes

- **USB tethering transport (UDP over `usb0` + auto-discovery):** Reuses the existing `detection-link` UDP wire format (port `5005`), echo, and 1 Hz Pi status with zero new Pi dependencies. The phone discovers the Pi's IP on the USB tethering subnet (`rndis*` / `ncm*` / `usb*`) automatically using a 4-byte `ESIG` discovery ping on the same UDP port, so the user never types an IP address.
- **Phone link mode setting (`Off` / `Bluetooth` / `USB cable` / `Auto`):** Replaces the single Bluetooth toggle in the phone app (`spikes/phone-probe`) with a four-way selector. `USB cable` uses USB directly; `Auto` runs Bluetooth as primary and automatically fails over to USB if Bluetooth disconnects, stalls, exceeds 80 ms RTT p95, or drops >= 5% of messages across two consecutive 1 s windows, while keeping a continuous sequence number across the handover.
- **Pi `usb` and `auto` transports:** Adds `link.transport: usb` and `link.transport: auto` (listening on BLE and USB/UDP simultaneously, forwarding status to both, and logging transport switches) to `code/led_node.py` and `code/link/`.
- **Debug logging and UI:** Logs active transport, USB tether interface presence, discovered Pi IP, and every fallback with trigger reason and `link seq=` into events, CSV, `esight-trace v1`, `report.json`, Pi `esight.log` health lines, and the phone's debug screen.

## Out of Scope

- Android Open Accessory (AOA v1 / `UsbAccessory`) raw bulk transport and USB-to-Serial (UART dongle) hardware.
- Changing the wire payload format (`detection-link` v2 belongs to `calm-led-rules`).
- Solving phone charging current limits on a Pi 3B+ USB-A port (a powered hub or PD splitter is a hardware choice if needed).

## Impact

- Pi (`code/`): `link/udp.py` (`ESIG` discovery reply), new `link/multi.py` (`MultiReceiver`), `led_node.py`, `config.yaml`, `esight_config.py`, `test_led_node.py`. No new Pi dependencies.
- Phone (`spikes/phone-probe/`): `AndroidManifest.xml` (`INTERNET` permission), new `PiLink.kt`, `UsbLink.kt`, `AutoLink.kt`, updates to `ProbeState.kt`, `BleLink.kt`, `ProbeService.kt`, `MainActivity.kt`, `MainUi.kt`, `DebugActivity.kt`, `ProbeLog.kt`, `Reports.kt`, `TRACE.md`, `versionCode` 10.
- Docs: `docs/detection-link.md`, `README.md`, `SETUP.md`, `AGENTS.md`.

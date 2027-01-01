# Tasks

## 1. Pi LED node (USB & Auto transport)
- [x] 1.1 Add `ESIG` discovery ping handling and cached last status reply to `code/link/udp.py`
- [x] 1.2 Add `code/link/multi.py` (`MultiReceiver`: UDP/USB + optional BLE, active transport tracking, dual status send)
- [x] 1.3 Wire `usb` and `auto` transports into `code/led_node.py`, `code/config.yaml`, `code/esight_config.py`, and health/switch logging
- [x] 1.4 Add unit tests in `code/test_led_node.py` for `ESIG` discovery, `MultiReceiver`, and `usb`/`auto` config/CLI

## 2. Phone app (USB link, Auto fallback, Settings UI, Logs)
- [x] 2.1 Add `INTERNET` permission to `AndroidManifest.xml` and `LinkMode` (`OFF`, `BLE`, `USB`, `AUTO`) to `ProbeState.kt`
- [x] 2.2 Extract `PiLink` interface, update `BleLink.kt` (`sendWithSeq`), and implement `UsbLink.kt` (USB interface detection, `ESIG` broadcast discovery, UDP scene/echo/status)
- [x] 2.3 Implement `AutoLink.kt` and `AutoLinkPolicy` (continuous `seq`, BLE → USB failover on disconnect/RTT/loss, USB unplug failback, structured event logging)
- [x] 2.4 Wire `LinkMode` into `ProbeService.kt`, `MainActivity.kt`, `MainUi.kt`, `DebugActivity.kt`, `ProbeLog.kt`, `Reports.kt`, and `radioState()` (`usb_tether`); bump `versionCode` to 10
- [x] 2.5 Add unit tests in `spikes/phone-probe/app/src/test/java/se/esight/probe/UsbLinkTest.kt` (USB loopback echo/discovery/status, interface matching, `AutoLinkPolicy` state transitions)

## 3. Docs and verification
- [x] 3.1 Update `docs/detection-link.md`, `spikes/phone-probe/TRACE.md`, `spikes/phone-probe/README.md`, `README.md`, `SETUP.md`, and `AGENTS.md`
- [x] 3.2 Verify log lines (`link_mode`, `link_tx`, `link_fb`, fallback event, Pi health `tx=`) appear in trace/report/log formats and explain a simulated failover run
- [ ] 3.3 Run local Python tests + `:core:test` and confirm GitHub Actions CI (`testReleaseUnitTest` + `assembleRelease`) passes on `antigravity/usb-link`
- [ ] 3.4 Verify on real Raspberry Pi 3B+ and Samsung S23+ with a USB-A to USB-C cable and wireless Android Auto (not possible from PC; for MK to run after syncing `phone-probe-latest`)

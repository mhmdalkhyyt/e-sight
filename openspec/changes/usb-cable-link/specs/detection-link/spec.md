# Spec Delta: detection-link

## ADDED Requirements

### Requirement: USB tethering transport with zero-config discovery
The detection link SHALL support a wired USB cable transport using Android USB tethering (UDP over the USB network interface on `link.udp_port`, default 5005) using the same scene, echo, and Pi status binary formats as UDP/BLE. While the Pi's IP is unknown, the phone SHALL broadcast a 4-byte `ESIG` discovery ping to the USB interface's subnet broadcast address, and the Pi's UDP receiver SHALL reply with its latest status packet (or `ESIG` before the first status) without treating the ping as an invalid scene message or affecting LEDs.

#### Scenario: Phone discovers Pi over USB tethering
- **WHEN** the phone is plugged into the Pi 3B+ with USB tethering enabled and `linkMode` is `USB` (or `Auto`)
- **THEN** the phone detects the USB network interface, sends `ESIG` to the interface broadcast address, receives the Pi's reply, locks onto the Pi's unicast IP, and starts streaming scene messages with echo RTT and 1 Hz Pi status

#### Scenario: Discovery ping does not pollute Pi error counters
- **WHEN** the Pi receives a 4-byte `ESIG` discovery ping on its UDP port
- **THEN** it replies to the sender without incrementing `invalid` or `version` counters and without changing the LED strip

### Requirement: Automatic Bluetooth-to-USB fallback
The phone SHALL offer a link mode setting with four choices: `Off`, `Bluetooth`, `USB cable`, and `Auto`. In `Auto` mode, Bluetooth LE SHALL be the primary transport while USB remains ready in standby. The phone SHALL automatically switch to USB when USB is connected and Bluetooth is disconnected for at least 2 s, or Bluetooth RTT p95 exceeds 80 ms or packet loss reaches 5% (with >= 10 messages in the window) for two consecutive 1 s evaluations. Sequence numbers SHALL remain continuous across the handover, and the Pi SHALL support `link.transport: auto` to listen on BLE and USB/UDP simultaneously without LED blackout on switch.

#### Scenario: Bluetooth slows down next to wireless Android Auto
- **WHEN** `linkMode` is `Auto`, USB is connected, and BLE RTT p95 stays above 80 ms for two consecutive 1 s windows
- **THEN** the phone switches scene transmission to USB with the next sequential `seq`, logs the fallback reason and `seq`, and the Pi continues lighting targets without a link timeout

#### Scenario: USB unplugged during fallback
- **WHEN** `Auto` mode is actively sending over USB and the USB cable is disconnected while Bluetooth is connected
- **THEN** the phone switches back to Bluetooth and logs the switch with `seq`

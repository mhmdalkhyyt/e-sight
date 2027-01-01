# Detection link, versions 1 and 2

The message a detector node (the phone app, or the PC simulator) sends to the
LED node (the Pi). Code: `code/link/protocol.py`. Test vectors shared with the
Android app: `code/link/vectors.json`. Behaviour: OpenSpec change
`split-phone-detector-pi-led`, `specs/detection-link` and `specs/led-hud`.

## Bytes

Little-endian, `6 + 5*N` bytes for `N` = 0 to 8 targets (6 to 46 bytes). `N`
follows from the length; any other length is invalid and dropped.

| Offset | Type | Field | Notes |
|---|---|---|---|
| 0 | u8 | version | `1` or `2`. A receiver drops other versions and logs once |
| 1 | u8 | flags | bit0 overflow (more than 8 tracked), bit1 degraded (heat/lighter model), bit2 test data; others 0 |
| 2 | u16 | seq | +1 per message, wraps at 65535 |
| 4 | u16 | ttl_ms | how long the targets stay valid; default 300 |

Then per target:

| Offset | Type | Field | Notes |
|---|---|---|---|
| +0 | u8 | track_id | stable while the person is tracked |
| +1 | i16 | bearing | 0.1 degree, 0 = straight ahead, negative = left, -1800..1800 |
| +3 | u8 | width | angular width in 0.5 degree |
| +4 | u8 | confidence | 0..255 = 0..1 |

With more than 8 people the sender keeps the 8 nearest to straight ahead and
sets the overflow flag.

### Version 2: urgency level

OpenSpec change `calm-led-rules`. Same header with `version = 2`; each target
has one more byte, so a message is `6 + 6*N` bytes (6 to 54):

| Offset | Type | Field | Notes |
|---|---|---|---|
| +5 | u8 | level | `0` seen (dim, no neighbours), `1` warn (bright, as v1). Other values are reserved and shown as `1` |

The LED node accepts both versions; every version 1 target is shown bright.
The echo is the received header, so a version 2 echo starts with `0x02`
(a status still starts with `0x81`). Vectors: `v2_*` in `vectors.json`, where
`decoded.version` is 2 and each target has a fifth field, the level.

On the Pi, a target missing from the next scene fades out over `led.fade_ms`
(150 ms, never past its TTL) instead of switching off; on link timeout every
target switches off at once. Dim colour: `colors.seen`.

## Rules

- **Whole scene:** each message replaces what is shown. A person missing from
  the newest message is gone.
- **Heartbeat:** a healthy sender with nobody in view sends the empty 6-byte
  message at least every 200 ms.
- **Silence when unhealthy:** the sender stops (rather than repeat old data)
  when the camera stalls or the model fails.
- **Order:** the receiver drops a message whose `seq` is not newer than the
  last one (16-bit serial arithmetic, for UDP reordering), except after a link
  timeout, so a restarted sender starting from 0 is accepted.
- **Expiry on the Pi:** a target is off no later than `ttl_ms` after its
  message, and never later than `link.timeout` (default 500 ms). With no valid
  message for `link.timeout` every target turns off; after `link.idle_after`
  (2 s) a dim idle marker shows on `link.idle_led`.

## Transports

**Bluetooth LE (car).** The Pi is the peripheral and advertises the name
`e-sight` and the service below. The phone requests MTU 247 (a 46-byte
message needs at least 49) and high connection priority.

| | UUID | Properties |
|---|---|---|
| Service | `6e5e0000-c1a5-4b2e-9f1d-3a7c2e8d5b10` | |
| Scene | `6e5e0001-c1a5-4b2e-9f1d-3a7c2e8d5b10` | write without response, one message per write |
| Echo | `6e5e0002-c1a5-4b2e-9f1d-3a7c2e8d5b10` | notify: the 6-byte header of each scene write, for round-trip timing |
| Status | `6e5e0003-c1a5-4b2e-9f1d-3a7c2e8d5b10` | notify + read: Pi status (below), once a second |

**UDP (development).** The same bytes, one message per datagram, to port
5005. The LED node sends each header back to the sender as the echo.

**USB cable (`usb` / `auto`, wired car backup).** Uses a plain USB-A to USB-C
cable between the Pi 3B+ and the phone with Android USB tethering enabled
(`rndis0` / `ncm0` / `usb0` on the phone, `usb0` on the Pi), carrying the same
UDP datagrams on port 5005 with zero extra Pi packages. While the Pi's IP is
unknown, the phone broadcasts a 4-byte discovery ping (`ESIG`) every 500 ms to
the USB interface's subnet broadcast address; the Pi's `UdpReceiver` answers
immediately with its latest 28-byte Pi status (or `ESIG` before the first
status) without incrementing `invalid` counters or touching LEDs. In `auto`
mode, the Pi listens on both BLE and USB/UDP (`MultiReceiver`), and the phone
uses Bluetooth as primary with automatic fallback to USB (continuous `seq`) if
BLE disconnects for 2 s, or RTT p95 > 80 ms or loss >= 5% for two consecutive
1 s windows.

## Pi status (Pi to detector)

For the phone's connection debug screen the LED node reports its state once
a second. BLE: notify + read on the status characteristic. UDP: a datagram to
the address of the last scene sender (the echo goes there too; tell them
apart by the first byte, `0x01` echo, `0x81` status). Code:
`encode_status`/`decode_status` in `code/link/protocol.py`, vectors under
`status_vectors` in `vectors.json`.

Little-endian, 28 bytes:

| Offset | Type | Field | Notes |
|---|---|---|---|
| 0 | u8 | type | `0x81` = status v1 |
| 1 | u8 | flags | bit0 link up, bit1 idle marker shown, bit2 LED strip error, bit3 simulated strip, bit4 undervoltage now, bit5 undervoltage since boot, bit6 throttled or frequency capped now, bit7 temperature limit now |
| 2 | u16 | last_seq | last scene shown |
| 4 | u16 | rx_rate | valid scenes per second x10, over the last second |
| 6 | u16 | lost | seq gaps since the node started (wraps) |
| 8 | u16 | stale | out-of-order or duplicate scenes (wraps) |
| 10 | u16 | invalid | bad length or wrong version (wraps) |
| 12 | i16 | cpu_temp | degrees C x10, -32768 = unknown |
| 14 | u8 | lit_targets | target LEDs lit now |
| 15 | u32 | uptime_s | seconds since the Pi booted; matches `mono=` in the Pi log |
| 19 | u8 | led_count | LEDs on the strip |
| 20 | 8 bytes | lit | bitmap of target LEDs lit now: LED i is bit i%8 of byte i/8 |

The PC simulator shows the same report as a HUD line when it runs with
`--send`.

## Example

Two people at -12.5° and +3.0°, seq 2, TTL 300 ms:

```
01 00 02 00 2c 01   04 83 ff 03 c8   07 1e 00 02 b4
ver fl seq   ttl    id bearing w conf id bearing w conf
```

# Detection link, version 1

The message a detector node (the phone app, or the PC simulator) sends to the
LED node (the Pi). Code: `code/link/protocol.py`. Test vectors shared with the
Android app: `code/link/vectors.json`. Behaviour: OpenSpec change
`split-phone-detector-pi-led`, `specs/detection-link` and `specs/led-hud`.

## Bytes

Little-endian, `6 + 5*N` bytes for `N` = 0 to 8 targets (6 to 46 bytes). `N`
follows from the length; any other length is invalid and dropped.

| Offset | Type | Field | Notes |
|---|---|---|---|
| 0 | u8 | version | `1`. A receiver drops other versions and logs once |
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

**UDP (development).** The same bytes, one message per datagram, to port
5005. The LED node sends each header back to the sender as the echo.

## Example

Two people at -12.5° and +3.0°, seq 2, TTL 300 ms:

```
01 00 02 00 2c 01   04 83 ff 03 c8   07 1e 00 02 b4
ver fl seq   ttl    id bearing w conf id bearing w conf
```

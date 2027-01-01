#!/usr/bin/env python3
"""
Detection-link message, versions 1 and 2.

Byte layout (little-endian), see docs/detection-link.md:

    header, 6 bytes:  u8 version | u8 flags | u16 seq | u16 ttl_ms
    per target, 5 bytes (v1) or 6 bytes (v2):
                         u8 track_id | i16 bearing (0.1 deg, negative = left)
                         | u8 width (0.5 deg) | u8 confidence (0..255 = 0..1)
                         | v2 only: u8 level (0 = seen/dim, 1 = warn/bright)

Version 1 targets have no level and count as warn (bright), as before v2.

A message holds 0 to 8 targets; the count follows from the length. Each
message is the whole current scene, and an empty message is the heartbeat.

Run `python3 -m link.protocol` from code/ to check the shared test vectors.
"""

import struct
from dataclasses import dataclass, field
from typing import List, Optional

VERSION = 1          # the version echoes start with; encode() defaults to it
VERSIONS = (1, 2)    # versions this node decodes
HEADER = struct.Struct('<BBHH')
TARGET = struct.Struct('<BhBB')      # v1
TARGET_V2 = struct.Struct('<BhBBB')  # v2: + level
TARGETS = {1: TARGET, 2: TARGET_V2}
MAX_TARGETS = 8
MAX_SIZE = HEADER.size + MAX_TARGETS * TARGET_V2.size  # 54 bytes (v1: 46)

LEVEL_SEEN = 0  # dim: seen, relevant
LEVEL_WARN = 1  # bright: watch out; also every v1 target and unknown levels

FLAG_OVERFLOW = 0x01  # more than MAX_TARGETS people were tracked
FLAG_DEGRADED = 0x02  # sender is throttling (heat) or running a lighter model
FLAG_TEST = 0x04      # dummy data from a test sender

# BLE GATT identifiers (Pi is the peripheral, the phone writes)
BLE_NAME = "e-sight"
BLE_SERVICE_UUID = "6e5e0000-c1a5-4b2e-9f1d-3a7c2e8d5b10"
BLE_SCENE_UUID = "6e5e0001-c1a5-4b2e-9f1d-3a7c2e8d5b10"  # write without response
BLE_ECHO_UUID = "6e5e0002-c1a5-4b2e-9f1d-3a7c2e8d5b10"   # notify: header echoed back
BLE_STATUS_UUID = "6e5e0003-c1a5-4b2e-9f1d-3a7c2e8d5b10" # notify + read: Pi status, once a second
UDP_PORT = 5005


# Pi -> detector status message (for the phone's connection debug screen)
STATUS_TYPE = 0x81  # first byte; an echo starts with VERSION (0x01) instead
STATUS = struct.Struct('<BBHHHHHhBIB8s')  # 28 bytes
ST_LINK_UP = 0x01        # a valid scene arrived within link.timeout
ST_IDLE = 0x02           # idle marker shown
ST_LED_ERROR = 0x04      # the strip has failed
ST_SIMULATED = 0x08      # --test: simulated strip, no real LEDs
ST_UNDERVOLT = 0x10      # undervoltage now
ST_UNDERVOLT_BOOT = 0x20  # undervoltage happened since boot
ST_THROTTLED = 0x40      # CPU throttled or frequency capped now
ST_TEMP_LIMIT = 0x80     # soft temperature limit active now
TEMP_UNKNOWN = -32768


class ProtocolError(ValueError):
    """The bytes are not a valid message"""


class VersionError(ProtocolError):
    """The message is from a protocol version this receiver doesn't support"""

    def __init__(self, version: int):
        super().__init__(f"unsupported detection-link version {version} "
                         f"(this node speaks {', '.join(map(str, VERSIONS))})")
        self.version = version


@dataclass
class Target:
    track_id: int
    bearing: float     # degrees, negative = left of straight ahead
    width: float = 0.0  # angular width in degrees
    confidence: float = 1.0
    level: int = LEVEL_WARN  # 0 seen (dim), 1 warn (bright); v1 messages are always warn


@dataclass
class Scene:
    seq: int
    ttl_ms: int = 300
    flags: int = 0
    targets: List[Target] = field(default_factory=list)
    version: int = VERSION  # wire version to encode with (decode sets the received one)


def _clamp(v: int, lo: int, hi: int) -> int:
    return lo if v < lo else hi if v > hi else v


def encode(scene: Scene) -> bytes:
    """
    Encode a scene. Targets beyond MAX_TARGETS are dropped (nearest to
    straight ahead are kept) and the overflow flag is set.
    """
    targets = scene.targets
    flags = scene.flags
    if len(targets) > MAX_TARGETS:
        targets = sorted(targets, key=lambda t: abs(t.bearing))[:MAX_TARGETS]
        flags |= FLAG_OVERFLOW
    if scene.version not in VERSIONS:
        raise VersionError(scene.version)
    out = bytearray(HEADER.pack(scene.version, flags & 0xFF, scene.seq & 0xFFFF,
                                _clamp(int(scene.ttl_ms), 0, 0xFFFF)))
    for t in targets:
        fields = (t.track_id & 0xFF,
                  _clamp(round(t.bearing * 10), -1800, 1800),
                  _clamp(round(t.width * 2), 0, 255),
                  _clamp(round(t.confidence * 255), 0, 255))
        if scene.version == 1:
            out += TARGET.pack(*fields)
        else:
            out += TARGET_V2.pack(*fields, _clamp(int(t.level), 0, 255))
    return bytes(out)


def decode(data: bytes) -> Scene:
    """
    Decode a message.

    Raises:
        VersionError: the version byte is not in VERSIONS
        ProtocolError: the length is not 6 + 5*N (v1) or 6 + 6*N (v2) with N <= 8
    """
    if len(data) < HEADER.size:
        raise ProtocolError(f"message too short ({len(data)} bytes)")
    version, flags, seq, ttl_ms = HEADER.unpack_from(data)
    if version not in VERSIONS:
        raise VersionError(version)
    fmt = TARGETS[version]
    body = len(data) - HEADER.size
    if body % fmt.size or body // fmt.size > MAX_TARGETS:
        raise ProtocolError(f"bad message length {len(data)} for version {version}")
    targets = []
    for off in range(HEADER.size, len(data), fmt.size):
        f = fmt.unpack_from(data, off)
        # Reserved levels (>1) show as warn: never dimmer than the sender may have meant
        level = LEVEL_WARN if version == 1 or f[4] > LEVEL_WARN else f[4]
        targets.append(Target(f[0], f[1] / 10.0, f[2] / 2.0, f[3] / 255.0, level))
    return Scene(seq, ttl_ms, flags, targets, version)


@dataclass
class Status:
    flags: int = 0
    last_seq: int = 0
    rx_rate: float = 0.0     # valid scenes per second
    lost: int = 0            # seq gaps since start
    stale: int = 0           # out-of-order or duplicate scenes since start
    invalid: int = 0         # bad length or wrong version since start
    cpu_temp: Optional[float] = None  # degrees C
    lit_targets: int = 0
    uptime_s: int = 0
    led_count: int = 60
    lit: List[int] = field(default_factory=list)  # target LED indices lit now


def encode_status(st: Status) -> bytes:
    """Encode a Pi status message (28 bytes)"""
    bitmap = bytearray(8)
    for i in st.lit:
        if 0 <= i < 64:
            bitmap[i // 8] |= 1 << (i % 8)
    temp = TEMP_UNKNOWN if st.cpu_temp is None else _clamp(round(st.cpu_temp * 10), -32767, 32767)
    return STATUS.pack(STATUS_TYPE, st.flags & 0xFF, st.last_seq & 0xFFFF,
                       _clamp(round(st.rx_rate * 10), 0, 0xFFFF), st.lost & 0xFFFF,
                       st.stale & 0xFFFF, st.invalid & 0xFFFF, temp,
                       _clamp(st.lit_targets, 0, 255), _clamp(int(st.uptime_s), 0, 0xFFFFFFFF),
                       _clamp(st.led_count, 0, 255), bytes(bitmap))


def decode_status(data: bytes) -> Status:
    """Decode a Pi status message; raises ProtocolError if it isn't one"""
    if len(data) != STATUS.size or data[0] != STATUS_TYPE:
        raise ProtocolError(f"not a status message ({len(data)} bytes)")
    (_, flags, seq, rate, lost, stale, invalid, temp, lit_n, uptime, count,
     bitmap) = STATUS.unpack(data)
    lit = [i for i in range(64) if bitmap[i // 8] >> (i % 8) & 1]
    return Status(flags, seq, rate / 10.0, lost, stale, invalid,
                  None if temp == TEMP_UNKNOWN else temp / 10.0, lit_n, uptime, count, lit)


def seq_newer(seq: int, last: int) -> bool:
    """True if seq comes after last, allowing for the 16-bit wrap"""
    return 0 < ((seq - last) & 0xFFFF) < 0x8000


def _check_vectors() -> int:
    """Round-trip every vector in vectors.json; returns the number of failures"""
    import json
    from pathlib import Path
    vectors = json.loads((Path(__file__).with_name('vectors.json')).read_text())['vectors']
    failures = 0
    for v in vectors:
        data = bytes.fromhex(v['hex'])
        try:
            scene = decode(data)
            got = {'seq': scene.seq, 'ttl_ms': scene.ttl_ms, 'flags': scene.flags,
                   'targets': [[t.track_id, round(t.bearing * 10), round(t.width * 2),
                                round(t.confidence * 255)] + ([t.level] if scene.version == 2 else [])
                               for t in scene.targets]}
            if scene.version != 1:
                got['version'] = scene.version
            want = v.get('decoded')
            ok = 'error' not in v and got == want
            if ok and v.get('reencodes', True):
                ok = encode(scene) == data
        except ProtocolError as e:
            got = f"{type(e).__name__}"
            ok = v.get('error') == got
        print(f"{'ok  ' if ok else 'FAIL'} {v['name']}" + ("" if ok else f": got {got}"))
        failures += not ok
    for v in json.loads((Path(__file__).with_name('vectors.json')).read_text()).get('status_vectors', []):
        data = bytes.fromhex(v['hex'])
        st = decode_status(data)
        got = {'flags': st.flags, 'last_seq': st.last_seq, 'rx_rate_x10': round(st.rx_rate * 10),
               'lost': st.lost, 'stale': st.stale, 'invalid': st.invalid,
               'cpu_temp_x10': TEMP_UNKNOWN if st.cpu_temp is None else round(st.cpu_temp * 10),
               'lit_targets': st.lit_targets, 'uptime_s': st.uptime_s, 'led_count': st.led_count,
               'lit': st.lit}
        ok = got == v['decoded'] and encode_status(st) == data
        print(f"{'ok  ' if ok else 'FAIL'} status {v['name']}" + ("" if ok else f": got {got}"))
        failures += not ok
    return failures


if __name__ == '__main__':
    raise SystemExit(1 if _check_vectors() else 0)

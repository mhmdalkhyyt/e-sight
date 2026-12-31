#!/usr/bin/env python3
"""
Detection-link message, version 1.

Byte layout (little-endian), see docs/detection-link.md:

    header, 6 bytes:  u8 version | u8 flags | u16 seq | u16 ttl_ms
    per target, 5 bytes: u8 track_id | i16 bearing (0.1 deg, negative = left)
                         | u8 width (0.5 deg) | u8 confidence (0..255 = 0..1)

A message holds 0 to 8 targets; the count follows from the length. Each
message is the whole current scene, and an empty message is the heartbeat.

Run `python3 -m link.protocol` from code/ to check the shared test vectors.
"""

import struct
from dataclasses import dataclass, field
from typing import List

VERSION = 1
HEADER = struct.Struct('<BBHH')
TARGET = struct.Struct('<BhBB')
MAX_TARGETS = 8
MAX_SIZE = HEADER.size + MAX_TARGETS * TARGET.size  # 46 bytes

FLAG_OVERFLOW = 0x01  # more than MAX_TARGETS people were tracked
FLAG_DEGRADED = 0x02  # sender is throttling (heat) or running a lighter model
FLAG_TEST = 0x04      # dummy data from a test sender

# BLE GATT identifiers (Pi is the peripheral, the phone writes)
BLE_NAME = "e-sight"
BLE_SERVICE_UUID = "6e5e0000-c1a5-4b2e-9f1d-3a7c2e8d5b10"
BLE_SCENE_UUID = "6e5e0001-c1a5-4b2e-9f1d-3a7c2e8d5b10"  # write without response
BLE_ECHO_UUID = "6e5e0002-c1a5-4b2e-9f1d-3a7c2e8d5b10"   # notify: header echoed back
UDP_PORT = 5005


class ProtocolError(ValueError):
    """The bytes are not a valid message"""


class VersionError(ProtocolError):
    """The message is from a protocol version this receiver doesn't support"""

    def __init__(self, version: int):
        super().__init__(f"unsupported detection-link version {version} (this node speaks {VERSION})")
        self.version = version


@dataclass
class Target:
    track_id: int
    bearing: float     # degrees, negative = left of straight ahead
    width: float = 0.0  # angular width in degrees
    confidence: float = 1.0


@dataclass
class Scene:
    seq: int
    ttl_ms: int = 300
    flags: int = 0
    targets: List[Target] = field(default_factory=list)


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
    out = bytearray(HEADER.pack(VERSION, flags & 0xFF, scene.seq & 0xFFFF,
                                _clamp(int(scene.ttl_ms), 0, 0xFFFF)))
    for t in targets:
        out += TARGET.pack(t.track_id & 0xFF,
                           _clamp(round(t.bearing * 10), -1800, 1800),
                           _clamp(round(t.width * 2), 0, 255),
                           _clamp(round(t.confidence * 255), 0, 255))
    return bytes(out)


def decode(data: bytes) -> Scene:
    """
    Decode a message.

    Raises:
        VersionError: the version byte is not VERSION
        ProtocolError: the length is not 6 + 5*N with N <= 8
    """
    if len(data) < HEADER.size:
        raise ProtocolError(f"message too short ({len(data)} bytes)")
    version, flags, seq, ttl_ms = HEADER.unpack_from(data)
    if version != VERSION:
        raise VersionError(version)
    body = len(data) - HEADER.size
    if body % TARGET.size or body // TARGET.size > MAX_TARGETS:
        raise ProtocolError(f"bad message length {len(data)}")
    targets = []
    for off in range(HEADER.size, len(data), TARGET.size):
        track_id, bearing, width, conf = TARGET.unpack_from(data, off)
        targets.append(Target(track_id, bearing / 10.0, width / 2.0, conf / 255.0))
    return Scene(seq, ttl_ms, flags, targets)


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
                                round(t.confidence * 255)] for t in scene.targets]}
            ok = 'error' not in v and got == v['decoded'] and encode(scene) == data
        except ProtocolError as e:
            got = f"{type(e).__name__}"
            ok = v.get('error') == got
        print(f"{'ok  ' if ok else 'FAIL'} {v['name']}" + ("" if ok else f": got {got}"))
        failures += not ok
    return failures


if __name__ == '__main__':
    raise SystemExit(1 if _check_vectors() else 0)

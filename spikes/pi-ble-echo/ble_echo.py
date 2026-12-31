#!/usr/bin/env python3
"""Spike S2: Bluetooth LE echo receiver for the Pi 3B+ (throw-away test, not the LED node).

Advertises as "e-sight" with the detection-link v1 service. Every message the phone writes to the
scene characteristic is answered with its 6-byte header on the echo characteristic (notify), so
the phone can measure the round trip. Once a second it notifies a Pi status message (CPU
temperature, undervoltage, receive rate) for the app's debug screen. Logs connects, sequence gaps and a health line.

    python3 ble_echo.py          # run the receiver (Ctrl+C to stop)
    python3 ble_echo.py dump     # pack the logs into esight-logs-<host>-<UTC>.tar.gz

Log lines start with UTC time and seconds since boot, the same format as the Pi LED node and the
phone app, so the phone and Pi logs can be lined up (also on "link seq=" when the Pi clock is off).
"""

import asyncio
import datetime as dt
import os
import socket
import struct
import sys
import tarfile
import time
from typing import Any, Optional

SERVICE = "6e5e0000-c1a5-4b2e-9f1d-3a7c2e8d5b10"
SCENE = "6e5e0001-c1a5-4b2e-9f1d-3a7c2e8d5b10"
ECHO = "6e5e0002-c1a5-4b2e-9f1d-3a7c2e8d5b10"
STATUS = "6e5e0003-c1a5-4b2e-9f1d-3a7c2e8d5b10"
LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "logs")
HEALTH_EVERY_S = 10


def utc_now() -> str:
    """UTC time with milliseconds and Z, matching the phone and LED node logs."""
    return dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


class Log:
    """Line-buffered log to stdout and logs/ble_echo_<UTC>.log (each line flushed, survives a crash)."""

    def __init__(self) -> None:
        os.makedirs(LOG_DIR, exist_ok=True)
        name = "ble_echo_" + dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ") + ".log"
        self.path = os.path.join(LOG_DIR, name)
        self.f = open(self.path, "a", buffering=1)

    def __call__(self, msg: str) -> None:
        line = f"{utc_now()} mono={time.monotonic():.3f} {msg}"
        print(line, flush=True)
        self.f.write(line + "\n")


class Stats:
    """Counts what arrives so the phone's numbers can be checked from the Pi side."""

    def __init__(self) -> None:
        self.rx = 0
        self.bad = 0
        self.gaps = 0
        self.missing = 0
        self.last_seq: Optional[int] = None
        self.last_rx = 0.0
        self.window_rx = 0
        self.max_gap_ms = 0.0
        self.connected = False
        self.status_rx = 0  # rx count at the last status message


def cpu_temp_x10() -> int:
    """Pi CPU temperature in 0.1 C, or -32768 if unknown."""
    try:
        with open("/sys/class/thermal/thermal_zone0/temp") as f:
            return int(f.read().strip()) // 100
    except (OSError, ValueError):
        return -32768


def throttled_flags() -> int:
    """Status flag bits 4-7 from the firmware's throttled register (0 if unavailable)."""
    try:
        with open("/sys/devices/platform/soc/soc:firmware/get_throttled") as f:
            t = int(f.read().strip(), 16)
    except (OSError, ValueError):
        return 0
    flags = 0
    if t & 0x1:
        flags |= 0x10  # undervoltage now
    if t & 0x10000:
        flags |= 0x20  # undervoltage since boot
    if t & 0x6:
        flags |= 0x40  # frequency capped or throttled now
    if t & 0x8:
        flags |= 0x80  # soft temperature limit now
    return flags


def status_bytes(st: Stats) -> bytes:
    """Pi status message v1 (type 0x81, 28 bytes, docs/detection-link.md). No LEDs here: bit3 simulated."""
    now = time.monotonic()
    rate_x10 = round((st.rx - st.status_rx) * 10)  # sent once a second
    st.status_rx = st.rx
    link_up = 0x01 if st.last_rx and now - st.last_rx < 0.5 else 0
    flags = link_up | 0x08 | throttled_flags()
    return struct.pack("<BBHHHHHhBIB8s", 0x81, flags, (st.last_seq or 0) & 0xFFFF,
                       min(rate_x10, 0xFFFF), st.missing & 0xFFFF, 0, st.bad & 0xFFFF,
                       cpu_temp_x10(), 0, int(now) & 0xFFFFFFFF, 60, bytes(8))


def on_write(log: Log, st: Stats, value: bytes) -> Optional[bytes]:
    """Check one scene message and return the bytes to echo (its header)."""
    now = time.monotonic()
    if not st.connected:
        st.connected = True
        log("phone connected (first write)")
    if len(value) < 6 or (len(value) - 6) % 5 != 0 or (len(value) - 6) // 5 > 8:
        st.bad += 1
        return None
    version, flags, seq, ttl = struct.unpack_from("<BBHH", value, 0)
    if version != 1:
        st.bad += 1
        return None
    if st.last_seq is not None:
        expected = (st.last_seq + 1) & 0xFFFF
        if seq != expected:
            missed = (seq - expected) & 0xFFFF
            if missed < 1000:
                st.gaps += 1
                st.missing += missed
            else:
                log(f"seq jump {st.last_seq} -> {seq} (phone restarted?) link seq={seq}")
    if st.last_rx:
        st.max_gap_ms = max(st.max_gap_ms, (now - st.last_rx) * 1000)
    st.last_seq = seq
    st.last_rx = now
    st.rx += 1
    st.window_rx += 1
    return bytes(value[:6])


async def run() -> None:
    from bless import (  # imported here so `dump` works without bless installed
        BlessGATTCharacteristic,
        BlessServer,
        GATTAttributePermissions,
        GATTCharacteristicProperties,
    )

    log = Log()
    st = Stats()
    log(f"ble_echo starting on {socket.gethostname()}, log {log.path}")
    loop = asyncio.get_running_loop()
    server = BlessServer(name="e-sight", loop=loop)

    def read_request(characteristic: BlessGATTCharacteristic, **kwargs: Any) -> bytearray:
        return characteristic.value or bytearray()

    def write_request(characteristic: BlessGATTCharacteristic, value: Any, **kwargs: Any) -> None:
        if str(characteristic.uuid).lower() != SCENE:
            return
        echo = on_write(log, st, bytes(value))
        if echo is not None:
            ch = server.get_characteristic(ECHO)
            ch.value = bytearray(echo)
            server.update_value(SERVICE, ECHO)

    server.read_request_func = read_request
    server.write_request_func = write_request
    await server.add_new_service(SERVICE)
    await server.add_new_characteristic(
        SERVICE, SCENE,
        GATTCharacteristicProperties.write_without_response | GATTCharacteristicProperties.write,
        None, GATTAttributePermissions.writeable)
    await server.add_new_characteristic(
        SERVICE, ECHO,
        GATTCharacteristicProperties.notify | GATTCharacteristicProperties.read,
        None, GATTAttributePermissions.readable)
    await server.add_new_characteristic(
        SERVICE, STATUS,
        GATTCharacteristicProperties.notify | GATTCharacteristicProperties.read,
        None, GATTAttributePermissions.readable)
    await server.start()
    log("advertising as e-sight; waiting for the phone (open the app, tick Bluetooth link test, START)")

    last = time.monotonic()
    tick = 0
    try:
        while True:
            await asyncio.sleep(1)
            sc = server.get_characteristic(STATUS)
            sc.value = bytearray(status_bytes(st))
            server.update_value(SERVICE, STATUS)
            tick += 1
            if tick % HEALTH_EVERY_S:
                continue
            now = time.monotonic()
            rate = st.window_rx / (now - last)
            if st.connected and now - st.last_rx > 2.0:
                st.connected = False
                log(f"phone silent for {now - st.last_rx:.1f} s (disconnected?) link seq={st.last_seq}")
            log(f"health link seq={st.last_seq} rx={st.rx} rate={rate:.1f}/s gaps={st.gaps} "
                f"missing={st.missing} bad={st.bad} max_gap_ms={st.max_gap_ms:.0f}")
            st.window_rx = 0
            st.max_gap_ms = 0.0
            last = now
    finally:
        log(f"stopping, rx={st.rx} gaps={st.gaps} missing={st.missing}")
        await server.stop()


def dump() -> None:
    """Pack every log into one file MK can copy off the Pi."""
    stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = f"esight-logs-{socket.gethostname()}-{stamp}.tar.gz"
    with tarfile.open(out, "w:gz") as tar:
        if os.path.isdir(LOG_DIR):
            tar.add(LOG_DIR, arcname="ble_echo_logs")
    print(f"wrote {os.path.abspath(out)}")


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "dump":
        dump()
    else:
        try:
            asyncio.run(run())
        except KeyboardInterrupt:
            pass

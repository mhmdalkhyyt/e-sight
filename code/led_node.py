#!/usr/bin/env python3
"""
E-sight LED node

The Pi side of the phone + Pi setup: receives detection-link messages from
the phone (or the PC simulator), maps each person's bearing to an LED and
lights the strip. No camera or model runs here.

    python3 led_node.py --test           # simulated strip, UDP on port 5005
    sudo python3 led_node.py             # real strip, transport from config.yaml
    python3 led_node.py --test --transport udp --port 5005

Fail-safe (see openspec led-hud): each message replaces what is shown, a
target turns off no later than the message's time-to-live, every target
turns off after link.timeout without a valid message, and after
link.idle_after a dim idle marker shows that nothing is detecting.
"""

import argparse
import sys
import time
from bisect import bisect_right
from typing import List, Optional, Sequence, Tuple

from esight_config import load_config
from esight_log import add_health, setup_logging
from led_display import LEDDisplay, LEDError, create_strip
from esight_log import read_cpu_temp, read_throttled
from link.protocol import (ST_IDLE, ST_LED_ERROR, ST_LINK_UP, ST_SIMULATED, ST_TEMP_LIMIT, ST_THROTTLED,
                           ST_UNDERVOLT, ST_UNDERVOLT_BOOT, ProtocolError, Scene, Status, VersionError,
                           decode, encode_status, seq_newer)


class BearingMapper:
    """
    Maps a bearing in degrees to an LED index.

    With calibration points [[bearing, led], ...] it interpolates linearly
    between them; without, it draws a straight line from -fov/2 (LED 0) to
    +fov/2 (last LED). Bearings outside the calibrated range give None.
    """

    def __init__(self, led_count: int, fov_degrees: float = 60.0,
                 points: Optional[Sequence[Sequence[float]]] = None):
        if points and len(points) >= 2:
            pts = sorted((float(b), float(i)) for b, i in points)
        else:
            half = fov_degrees / 2.0
            pts = [(-half, 0.0), (half, float(led_count - 1))]
        self.bearings = [b for b, _ in pts]
        self.leds = [i for _, i in pts]
        self.led_count = led_count

    @classmethod
    def from_config(cls, config: dict) -> 'BearingMapper':
        cal = config['calibration']
        return cls(config['led']['count'], cal['fov_degrees'], cal.get('points'))

    def led_for(self, bearing: float) -> Optional[int]:
        b = self.bearings
        if bearing < b[0] or bearing > b[-1]:
            return None
        k = min(bisect_right(b, bearing), len(b) - 1)
        b0, b1 = b[k - 1], b[k]
        i0, i1 = self.leds[k - 1], self.leds[k]
        pos = i0 if b1 == b0 else i0 + (i1 - i0) * (bearing - b0) / (b1 - b0)
        idx = int(pos + 0.5)
        return idx if 0 <= idx < self.led_count else None


class LEDNode:
    """
    Turns received messages into LED state and enforces the link fail-safe.

    handle() takes the raw bytes of each message; tick() must be called
    often (every few tens of ms) to apply the link timeout and idle marker.
    """

    def __init__(self, display: LEDDisplay, config: dict, clock=time.monotonic, debug: bool = False):
        self.display = display
        self.mapper = BearingMapper.from_config(config)
        self.clock = clock
        self.debug = debug
        link = config['link']
        self.timeout = float(link['timeout'])
        self.idle_after = float(link['idle_after'])

        self.last_valid = None  # time of the last valid message
        self.last_seq = None
        self.started = clock()
        self.connected = False
        self.idle = False
        self.active_transport = 'none'
        self.stats = {'received': 0, 'shown': 0, 'invalid': 0, 'stale': 0, 'version': 0, 'lost': 0}
        self.simulated = bool(config['mode'].get('test'))
        self._rate_t = clock()
        self._rate_shown = 0
        self._bad_versions = set()

    def handle(self, data: bytes, transport: Optional[str] = None) -> bool:
        """Apply one message; returns True if it was valid and shown"""
        self.stats['received'] += 1
        now = self.clock()
        try:
            scene = decode(data)
        except VersionError as e:
            self.stats['version'] += 1
            if e.version not in self._bad_versions:
                self._bad_versions.add(e.version)
                print(f"\n⚠️  {e}; ignoring those messages", file=sys.stderr)
            return False
        except ProtocolError as e:
            self.stats['invalid'] += 1
            if self.debug:
                print(f"\n⚠️  bad message: {e}", file=sys.stderr)
            return False

        link_alive = self.last_valid is not None and now - self.last_valid <= self.timeout
        if link_alive and self.last_seq is not None and not seq_newer(scene.seq, self.last_seq):
            self.stats['stale'] += 1  # duplicate or reordered (UDP)
            return False

        if link_alive and self.last_seq is not None:
            self.stats['lost'] += ((scene.seq - self.last_seq) & 0xFFFF) - 1  # gaps in seq
        self.last_valid = now
        self.last_seq = scene.seq
        self.stats['shown'] += 1
        if not self.connected:
            self.connected = True
            via = f" via {transport}" if transport and transport != 'none' else ""
            print(f"\n🔗 Detector connected{via} (seq {scene.seq})")
        if transport and transport != 'none' and transport != self.active_transport:
            if self.active_transport != 'none':
                print(f"\n🔀 Link transport -> {transport} (seq {scene.seq})")
            self.active_transport = transport
        self._set_idle(False)

        mapped = [(led, t.level) for led, t in zip(self._map(scene), scene.targets) if led is not None]
        # A target never outlives the message's TTL, nor the link timeout
        ttl = min(scene.ttl_ms / 1000.0, self.timeout)
        self.display.show_scene([m[0] for m in mapped], ttl, [m[1] for m in mapped])
        if self.debug:
            desc = ", ".join(f"#{t.track_id} {t.bearing:+.1f}° {'bright' if t.level else 'dim'} → {led}"
                             for t, led in zip(scene.targets, self._map(scene)))
            print(f"seq {scene.seq:5d} flags {scene.flags:#04x} ttl {scene.ttl_ms} ms: {desc or 'empty'}")
        return True

    def health(self) -> str:
        """Link counters for the periodic health line in the log"""
        s = self.stats
        return (f"link connected={int(self.connected)} tx={self.active_transport} seq={self.last_seq} rx={s['received']} "
                f"shown={s['shown']} lost={s['lost']} stale={s['stale']} invalid={s['invalid']} "
                f"version={s['version']}")

    def status(self) -> Status:
        """
        Pi status for the detector's debug screen. The message rate is
        averaged since the previous call, so call it once a second.
        """
        now = self.clock()
        dt = now - self._rate_t
        rate = (self.stats['shown'] - self._rate_shown) / dt if dt > 0 else 0.0
        self._rate_t, self._rate_shown = now, self.stats['shown']

        flags = 0
        if self.connected:
            flags |= ST_LINK_UP
        if self.idle:
            flags |= ST_IDLE
        if self.display.failed:
            flags |= ST_LED_ERROR
        if self.simulated:
            flags |= ST_SIMULATED
        throttled = read_throttled()
        if throttled:
            for bit, flag in ((0x1, ST_UNDERVOLT), (0x10000, ST_UNDERVOLT_BOOT),
                              (0x6, ST_THROTTLED), (0x8, ST_TEMP_LIMIT)):
                if throttled & bit:
                    flags |= flag
        lit = self.display.shown_targets()
        s = self.stats
        return Status(flags=flags, last_seq=self.last_seq or 0, rx_rate=rate, lost=s['lost'],
                      stale=s['stale'], invalid=s['invalid'] + s['version'], cpu_temp=read_cpu_temp(),
                      lit_targets=len(lit), uptime_s=int(time.monotonic()),
                      led_count=self.mapper.led_count, lit=lit)

    def _map(self, scene: Scene) -> List[Optional[int]]:
        return [self.mapper.led_for(t.bearing) for t in scene.targets]

    def leds_for(self, scene: Scene) -> List[int]:
        """LED indices for a scene's targets (targets outside the calibrated range are dropped)"""
        return [led for led in self._map(scene) if led is not None]

    def tick(self):
        """Apply the link timeout and idle marker; call this regularly"""
        now = self.clock()
        since = now - (self.last_valid if self.last_valid is not None else self.started)
        if self.connected and since > self.timeout:
            self.connected = False
            self.display.clear()
            print(f"\n🔌 No messages for {self.timeout:g} s: targets off (last seq {self.last_seq})")
        if since > self.idle_after:
            self._set_idle(True)

    def _set_idle(self, idle: bool):
        if idle != self.idle:
            self.idle = idle
            self.display.set_idle(idle)


def open_receiver(config: dict):
    """Create the receiver for link.transport ('udp', 'ble', 'usb', or 'auto')"""
    link = config['link']
    transport = link['transport']
    if transport == 'udp':
        from link.udp import UdpReceiver
        return UdpReceiver(link['udp_host'], int(link['udp_port']), echo=link['echo'])
    if transport == 'usb':
        from link.udp import UdpReceiver
        return UdpReceiver(link['udp_host'], int(link['udp_port']), echo=link['echo'],
                           label='USB/UDP', source_name='usb')
    if transport == 'ble':
        from link.ble import BleReceiver
        return BleReceiver(link['ble_name'], echo=link['echo'])
    if transport == 'auto':
        from link.multi import MultiReceiver
        from link.udp import UdpReceiver
        receivers = [('usb', UdpReceiver(link['udp_host'], int(link['udp_port']), echo=link['echo'],
                                         label='USB/UDP', source_name='usb'))]
        try:
            from link.ble import BleReceiver
            receivers.append(('ble', BleReceiver(link['ble_name'], echo=link['echo'])))
        except RuntimeError as e:
            print(f"⚠️  BLE unavailable in auto mode ({e}); listening on USB/UDP only", file=sys.stderr)
        return MultiReceiver(receivers)
    raise SystemExit(f"Unknown link.transport {transport!r} (use 'udp', 'ble', 'usb', or 'auto')")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description='E-sight LED node: lights the strip from detection-link messages')
    parser.add_argument('--test', action='store_true', help='Simulated LED strip (no hardware required)')
    parser.add_argument('--config', type=str, default='config.yaml', help='Path to config file')
    parser.add_argument('--debug', action='store_true', help='Print every message')
    parser.add_argument('--transport', choices=['udp', 'ble', 'usb', 'auto'], help='Override link.transport')
    parser.add_argument('--port', type=int, help='Override link.udp_port')
    return parser


def main(argv=None):
    # Windows consoles may not be UTF-8; don't crash on the emoji in log lines
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(errors='replace')
    args = build_parser().parse_args(argv)
    config = load_config(args.config)
    if args.test:
        config['mode']['test'] = True
    if args.debug:
        config['mode']['debug'] = True
    if args.transport:
        config['link']['transport'] = args.transport
    if args.port:
        config['link']['udp_port'] = args.port
    test_mode = config['mode']['test']
    debug = config['mode']['debug']
    folder = setup_logging(config, 'led_node')

    print("=" * 80)
    print("🚗 E-sight LED node")
    print("=" * 80)
    print(f"Mode: {'TEST (Simulation)' if test_mode else 'PRODUCTION (Hardware)'}")
    cal = config['calibration']
    print(f"Calibration: {len(cal.get('points') or [])} points" if cal.get('points') and len(cal['points']) >= 2
          else f"Calibration: straight line over {cal['fov_degrees']:g}°")
    print(f"Link timeout {config['link']['timeout']:g} s, idle marker after {config['link']['idle_after']:g} s")
    if folder:
        print(f"Log: {folder} (collect with: python3 logdump.py)")

    display = LEDDisplay(create_strip(config, test_mode), config)
    display.start()
    try:
        receiver = open_receiver(config)
    except (OSError, RuntimeError) as e:
        print(f"❌ Could not open the link: {e}")
        display.stop()
        sys.exit(1)
    print(f"📡 Listening on {receiver.description}")
    print("=" * 80)

    node = LEDNode(display, config, debug=debug)
    add_health(node.health)
    exit_code = 0
    next_status = time.monotonic() + 1.0
    try:
        while True:
            data = receiver.recv(timeout=0.02)
            if data is not None:
                tx = getattr(receiver, 'active_transport', getattr(receiver, 'source_name', None))
                node.handle(data, transport=tx)
            node.tick()
            if time.monotonic() >= next_status:  # status for the phone's debug screen
                next_status += 1.0
                receiver.send_status(encode_status(node.status()))
            if display._error:
                raise display._error
    except KeyboardInterrupt:
        print("\n\n🛑 Stopping LED node...")
    except LEDError as e:
        print(f"\n\n❌ {e}")
        exit_code = 1
    finally:
        receiver.close()
        display.stop()
        s = node.stats
        print(f"📊 {s['received']} messages: {s['shown']} shown, {s['lost']} lost, {s['stale']} out of order, "
              f"{s['invalid']} invalid, {s['version']} wrong version")
    sys.exit(exit_code)


if __name__ == "__main__":
    main()

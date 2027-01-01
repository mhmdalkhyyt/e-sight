#!/usr/bin/env python3
"""
Checks for the detection link and the LED node (no hardware, no network).

    python3 -m unittest test_led_node -v      (from code/)

Each test named after a scenario checks that scenario from
openspec/changes/split-phone-detector-pi-led/specs/.
"""

import contextlib
import io
import json
import socket
import unittest
from pathlib import Path

from esight_config import create_default_config
from led_display import LEDDisplay
from led_node import BearingMapper, LEDNode
from link.protocol import (FLAG_OVERFLOW, MAX_SIZE, ProtocolError, Scene, Target, VersionError,
                           decode, encode)


class Clock:
    def __init__(self):
        self.t = 100.0

    def __call__(self):
        return self.t


class Strip:
    """In-memory strip with the rpi_ws281x methods LEDDisplay uses"""

    def __init__(self, n):
        self.pixels = [0] * n
        self.shown = list(self.pixels)

    def setPixelColor(self, i, c):
        self.pixels[i] = c

    def show(self):
        self.shown = list(self.pixels)

    def lit(self):
        return [i for i, c in enumerate(self.shown) if c]


def msg2(seq, *targets, ttl=300):
    """Version 2 message from (bearing, level) pairs"""
    return encode(Scene(seq, ttl, 0, [Target(i, b, level=lv) for i, (b, lv) in enumerate(targets)], 2))


def msg(seq, *bearings, ttl=300, version=None):
    data = encode(Scene(seq, ttl, 0, [Target(i, b) for i, b in enumerate(bearings)]))
    return data if version is None else bytes([version]) + data[1:]


class NodeTest(unittest.TestCase):
    def setUp(self):
        self.config = create_default_config()
        self.clock = Clock()
        self.strip = Strip(60)
        self.display = LEDDisplay(self.strip, self.config, clock=self.clock)
        with contextlib.redirect_stdout(io.StringIO()):
            self.node = LEDNode(self.display, self.config, clock=self.clock)
        self.idle_led = self.config['link']['idle_led']

    def step(self, dt=0.0, data=None):
        """Advance time, deliver a message, run the watchdog and render"""
        self.clock.t += dt
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            if data is not None:
                self.node.handle(data)
            self.node.tick()
            self.display.refresh()
        self.log = out.getvalue()
        return self.strip.lit()

    def targets(self):
        """Lit LEDs that are target colour (not neighbours or the idle marker)"""
        return [i for i, c in enumerate(self.strip.shown) if c == self.display.target_color]

    # led-hud: Remote input mode
    def test_new_scene_arrives(self):
        m = self.node.mapper
        a, b = -30 + 10 / 59 * 60, -30 + 40 / 59 * 60  # bearings of LEDs 10 and 40
        self.step(0, msg(1, a, b))
        self.assertEqual(self.targets(), [10, 40])
        c = -30 + 25 / 59 * 60
        self.assertEqual(m.led_for(c), 25)
        self.step(0.03, msg(2, c))
        self.assertEqual(self.targets(), [25])  # 10 and 40 are fading out (calm-led-rules)
        self.assertEqual(self.display.shown_targets(), [25])
        lit = self.step(0.16)  # fade over
        self.assertEqual(lit, [24, 25, 26])

    # led-hud: Bearing to LED calibration
    def test_uncalibrated_default(self):
        m = BearingMapper(60, 60.0)
        self.assertIn(m.led_for(0), (29, 30))
        self.assertEqual(m.led_for(-30), 0)
        self.assertEqual(m.led_for(30), 59)
        self.assertIsNone(m.led_for(-30.1))
        self.assertIsNone(m.led_for(45))

    def test_calibration_points(self):
        m = BearingMapper(60, 60.0, [[20, 50], [-20, 5], [0, 35]])  # unsorted, uneven
        self.assertEqual(m.led_for(-20), 5)
        self.assertEqual(m.led_for(-10), 20)
        self.assertEqual(m.led_for(0), 35)
        self.assertEqual(m.led_for(10), 43)  # 42.5 rounds up
        self.assertIsNone(m.led_for(21))

    # led-hud: Target expiry
    def test_messages_stop_mid_scene(self):
        self.step(0, msg(1, 0.0, ttl=300))
        self.assertEqual(self.targets(), [30])
        self.step(0.29)
        self.assertEqual(self.targets(), [30])
        self.step(0.02)  # 310 ms after the message
        self.assertEqual(self.targets(), [])

    def test_ttl_capped_by_link_timeout(self):
        self.step(0, msg(1, 0.0, ttl=60000))
        self.step(0.51)
        self.assertEqual(self.targets(), [])

    # led-hud: Link-loss fail-safe
    def test_phone_app_is_closed(self):
        for i in range(10):
            self.step(0.05, msg(i, 5.0))
        self.assertTrue(self.targets())
        self.step(0.5)
        self.assertEqual(self.strip.lit(), [])  # dark after link.timeout, no marker yet
        self.step(1.6)  # 2.1 s without messages
        self.assertEqual(self.strip.lit(), [self.idle_led])
        self.assertEqual(self.targets(), [])

    def test_idle_marker_at_start(self):
        self.assertEqual(self.step(0), [])
        self.assertEqual(self.step(2.1), [self.idle_led])

    def test_link_comes_back(self):
        self.step(3.0)
        self.assertEqual(self.strip.lit(), [self.idle_led])
        self.step(0, msg(500, 0.0))
        self.assertEqual(self.strip.lit(), [29, 30, 31])

    def test_heartbeat_keeps_link_up(self):
        self.step(0, msg(1))
        for i in range(2, 40):  # 7.6 s of empty messages every 200 ms
            lit = self.step(0.2, msg(i))
        self.assertEqual(lit, [])  # no idle marker while the detector is healthy

    # detection-link: Versioning
    def test_newer_phone_app(self):
        self.step(0, msg(1, 0.0, version=3))
        self.assertEqual(self.targets(), [])
        self.assertEqual(self.log.count('version'), 1)
        self.step(0.05, msg(2, 0.0, version=3))
        self.assertEqual(self.log, '')  # logged only once
        self.assertEqual(self.node.stats['version'], 2)

    # detection-link: Whole-scene semantics, ordering
    def test_person_leaves_the_view(self):
        self.step(0, msg(1, -10.0, 10.0))
        self.assertEqual(len(self.targets()), 2)
        self.step(0.03, msg(2, 10.0))
        self.assertEqual(len(self.targets()), 1)

    def test_out_of_order_dropped(self):
        self.step(0, msg(10, 0.0))
        self.step(0.01, msg(9, 20.0))
        self.assertEqual(self.targets(), [30])
        self.assertEqual(self.node.stats['stale'], 1)
        self.step(0.01, msg(11, 20.0))  # wraps fine too
        self.assertEqual(self.targets(), [49])  # 20° -> 49.2

    def test_seq_wrap(self):
        self.step(0, msg(65535, 0.0))
        self.step(0.01, msg(0, 20.0))
        self.assertEqual(self.targets(), [49])  # 20° -> 49.2

    def test_restarted_sender_accepted_after_timeout(self):
        self.step(0, msg(40000, 0.0))
        self.step(0.6, msg(0, 20.0))  # sender restarted from 0 after a gap
        self.assertEqual(self.targets(), [49])  # 20° -> 49.2

    def test_status_report(self):
        from link.protocol import ST_IDLE, ST_LINK_UP, ST_SIMULATED, decode_status, encode_status
        self.config['mode']['test'] = True
        st = self.node.status()
        self.assertFalse(st.flags & ST_LINK_UP)
        self.step(2.1)
        self.assertTrue(self.node.status().flags & ST_IDLE)
        self.node.simulated = True
        self.step(0, msg(1, 0.0))
        for seq in (2, 3, 6, 7):  # 4 and 5 lost
            self.step(0.05, msg(seq, 0.0))
        self.clock.t += 0.8
        st = decode_status(encode_status(self.node.status()))
        self.assertEqual(st.flags & (ST_LINK_UP | ST_IDLE | ST_SIMULATED), ST_LINK_UP | ST_SIMULATED)
        self.assertEqual((st.last_seq, st.lost, st.lit_targets, st.lit, st.led_count), (7, 2, 1, [30], 60))
        self.assertAlmostEqual(st.rx_rate, 5.0, places=1)  # 5 scenes since the last status, 1.0 s ago

    def test_garbage_ignored(self):
        self.step(0, msg(1, 0.0))
        self.step(0.01, b'\x01\x00\x02')
        self.step(0.01, b'hello world, not a message at all')
        self.assertEqual(self.targets(), [30])
        self.assertEqual(self.node.stats['invalid'] + self.node.stats['version'], 2)


class ProtocolTest(unittest.TestCase):
    def test_vectors(self):
        vectors = json.loads(Path(__file__).with_name('link').joinpath('vectors.json').read_text())
        for v in vectors['vectors']:
            data = bytes.fromhex(v['hex'])
            with self.subTest(v['name']):
                if 'error' in v:
                    with self.assertRaises(ProtocolError) as cm:
                        decode(data)
                    self.assertEqual(type(cm.exception).__name__, v['error'])
                    continue
                s = decode(data)
                d = v['decoded']
                self.assertEqual((s.seq, s.ttl_ms, s.flags), (d['seq'], d['ttl_ms'], d['flags']))
                self.assertEqual(s.version, d.get('version', 1))
                self.assertEqual([[t.track_id, round(t.bearing * 10), round(t.width * 2),
                                   round(t.confidence * 255)] + ([t.level] if s.version == 2 else [])
                                  for t in s.targets], d['targets'])
                if v.get('reencodes', True):
                    self.assertEqual(encode(s), data)

    def test_two_people(self):
        s = decode(encode(Scene(1, targets=[Target(1, -12.5), Target(2, 3.0)])))
        self.assertEqual([round(t.bearing * 10) for t in s.targets], [-125, 30])

    def test_more_than_8_people(self):
        targets = [Target(i, b) for i, b in enumerate([40, -35, 1, -2, 3, 20, -20, 10, -10, 30, -30])]
        data = encode(Scene(1, targets=targets))
        self.assertLessEqual(len(data), 64)
        self.assertEqual(len(data), 46)  # v1: 6 + 5*8
        v2 = encode(Scene(1, targets=targets, version=2))
        self.assertLessEqual(len(v2), 64)  # calm-led-rules: Message size with levels
        self.assertEqual(len(v2), MAX_SIZE)
        s = decode(data)
        self.assertTrue(s.flags & FLAG_OVERFLOW)
        kept = sorted(abs(t.bearing) for t in s.targets)
        self.assertEqual(kept[:7], [1, 2, 3, 10, 10, 20, 20])  # nearest to straight ahead
        self.assertEqual(kept[7], 30)  # one of the two at 30 degrees; 35 and 40 dropped

    def test_version_error_type(self):
        with self.assertRaises(VersionError):
            decode(bytes([3, 0, 0, 0, 0, 0]))


class LevelTest(unittest.TestCase):
    """openspec/changes/calm-led-rules: led-hud and detection-link deltas"""
    setUp = NodeTest.setUp
    step = NodeTest.step
    targets = NodeTest.targets

    def colour(self, i):
        return self.strip.shown[i]

    # detection-link: Target urgency level / Mixed levels; led-hud: Dim and bright together
    def test_mixed_levels(self):
        self.step(0, msg2(1, (-20.0, 0), (0.0, 1)))
        dim, bright = self.node.mapper.led_for(-20.0), self.node.mapper.led_for(0.0)
        self.assertEqual(self.colour(dim), self.display.seen_color)
        self.assertEqual(self.colour(dim - 1), 0)  # no neighbours around a dim target
        self.assertEqual(self.colour(dim + 1), 0)
        self.assertEqual(self.colour(bright), self.display.target_color)
        self.assertEqual(self.colour(bright - 1), self.display.neighbor_color)
        self.assertEqual(self.display.shown_levels(), {dim: 0, bright: 1})

    # detection-link: Older phone app; led-hud: Old detector without levels
    def test_v1_is_bright(self):
        self.step(0, msg(1, 0.0))
        self.assertEqual(self.targets(), [self.node.mapper.led_for(0.0)])

    def test_level_rises_on_next_scene(self):
        led = self.node.mapper.led_for(0.0)
        self.step(0, msg2(1, (0.0, 0)))
        self.assertEqual(self.colour(led), self.display.seen_color)
        self.step(0.05, msg2(2, (0.0, 1)))
        self.assertEqual(self.colour(led), self.display.target_color)

    # led-hud: Fade-out / Person no longer reported
    def test_fade_out(self):
        led = self.node.mapper.led_for(0.0)
        self.step(0, msg2(1, (0.0, 1)))
        self.step(0.05, msg2(2))  # empty: the person has left
        first = self.colour(led)
        self.assertNotEqual(first, 0)
        self.assertNotEqual(first, self.display.target_color)  # dimmer at once
        self.assertEqual(self.display.shown_targets(), [])  # not reported as lit
        self.step(0.1, msg2(3))
        later = self.colour(led)
        self.assertLess(later & 0xFF, first & 0xFF)  # still fading (blue channel)
        self.step(0.06, msg2(4))  # 160 ms after it left
        self.assertEqual(self.strip.lit(), [])

    def test_fade_never_past_ttl(self):
        led = self.node.mapper.led_for(0.0)
        self.step(0, msg2(1, (0.0, 1), ttl=100))
        self.step(0.05, msg2(2, ttl=100))  # fade would end at 200 ms, TTL ends at 100 ms
        self.assertNotEqual(self.colour(led), 0)
        self.step(0.051)
        self.assertEqual(self.strip.lit(), [])

    # led-hud: Fade-out / Link lost
    def test_link_lost_no_fade(self):
        self.step(0, msg2(1, (0.0, 1)))
        self.step(0.4, msg2(2, (0.0, 1)))
        self.step(0.51)  # link timeout: off at once
        self.assertEqual([i for i in self.strip.lit() if i != self.idle_led], [])

    def test_reserved_level_is_bright(self):
        data = bytearray(msg2(1, (0.0, 0)))
        data[-1] = 9
        self.step(0, bytes(data))
        self.assertEqual(self.targets(), [self.node.mapper.led_for(0.0)])


class UdpTest(unittest.TestCase):
    def test_send_receive_echo(self):
        from link.udp import UdpReceiver, UdpSender, parse_address
        self.assertEqual(parse_address('10.0.0.5'), ('10.0.0.5', 5005))
        self.assertEqual(parse_address('10.0.0.5:6000'), ('10.0.0.5', 6000))
        rx = UdpReceiver('127.0.0.1', 0)
        port = rx.sock.getsockname()[1]
        tx = UdpSender(f'127.0.0.1:{port}')
        try:
            data = msg(7, 1.5)
            tx.send(data)
            self.assertEqual(rx.recv(1.0), data)
            tx.sock.settimeout(1.0)
            echo, _ = tx.sock.recvfrom(64)
            self.assertEqual(echo, data[:6])
            self.assertIsNone(rx.recv(0.01))
            from link.protocol import Status, encode_status
            rx.send_status(encode_status(Status(last_seq=7, lit=[3])))
            tx.sock.settimeout(None)
            tx.sock.setblocking(False)
            import time
            for _ in range(50):
                if tx.poll_status():
                    break
                time.sleep(0.01)
            self.assertEqual((tx.status.last_seq, tx.status.lit), (7, [3]))
        except socket.timeout:
            self.fail("no UDP echo")
        finally:
            rx.close()
            tx.close()

    def test_discovery_ping_replies_without_polluting_node(self):
        from link.protocol import Status, decode_status, encode_status
        from link.udp import DISCOVERY_PING, UdpReceiver
        rx = UdpReceiver('127.0.0.1', 0, label='USB/UDP', source_name='usb')
        port = rx.sock.getsockname()[1]
        client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        client.settimeout(1.0)
        try:
            # Before any status is cached, ESIG replies with ESIG and recv() returns None
            client.sendto(DISCOVERY_PING, ('127.0.0.1', port))
            self.assertIsNone(rx.recv(0.05))
            reply, _ = client.recvfrom(64)
            self.assertEqual(reply, DISCOVERY_PING)

            # Once status is cached, ESIG replies with the 28-byte Pi status immediately
            rx.send_status(encode_status(Status(last_seq=42, lit=[10])))
            # Drain the unicast send_status sent to client (peer was set on first ping)
            _, _ = client.recvfrom(64)
            client.sendto(DISCOVERY_PING, ('127.0.0.1', port))
            self.assertIsNone(rx.recv(0.05))
            reply2, _ = client.recvfrom(64)
            st = decode_status(reply2)
            self.assertEqual((st.last_seq, st.lit), (42, [10]))
        finally:
            rx.close()
            client.close()


class MultiReceiverTest(unittest.TestCase):
    def test_receives_from_both_and_logs_transport_switch(self):
        from link.multi import MultiReceiver

        class FakeRx:
            def __init__(self, desc):
                self.description = desc
                self.inbox = []
                self.statuses = []
                self.closed = False

            def recv(self, timeout):
                return self.inbox.pop(0) if self.inbox else None

            def send_status(self, data):
                self.statuses.append(data)

            def close(self):
                self.closed = True

        usb_rx = FakeRx('USB/UDP 0.0.0.0:5005')
        ble_rx = FakeRx("BLE 'e-sight'")
        multi = MultiReceiver([('usb', usb_rx), ('ble', ble_rx)])

        cfg = create_default_config()
        clock = Clock()
        strip = Strip(60)
        display = LEDDisplay(strip, cfg, clock=clock)
        with contextlib.redirect_stdout(io.StringIO()):
            node = LEDNode(display, cfg, clock=clock)

        ble_rx.inbox.append(msg(10, 0.0))

        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            d1 = multi.recv(0.05)
            self.assertEqual(multi.active_transport, 'ble')
            self.assertTrue(node.handle(d1, transport=multi.active_transport))
            clock.t += 0.03
            usb_rx.inbox.append(msg(11, 10.0))  # seamless failover with continuous seq
            d2 = multi.recv(0.05)
            self.assertEqual(multi.active_transport, 'usb')
            self.assertTrue(node.handle(d2, transport=multi.active_transport))
        log_text = out.getvalue()
        self.assertIn('Link transport -> usb (seq 11)', log_text)
        self.assertEqual(node.stats['lost'], 0)
        self.assertEqual(node.stats['stale'], 0)
        self.assertIn('tx=usb', node.health())

        multi.send_status(b'status-bytes')
        self.assertEqual(usb_rx.statuses, [b'status-bytes'])
        self.assertEqual(ble_rx.statuses, [b'status-bytes'])
        multi.close()
        self.assertTrue(usb_rx.closed and ble_rx.closed)

    def test_open_receiver_usb_and_auto(self):
        from led_node import open_receiver
        cfg = create_default_config()
        cfg['link']['udp_host'] = '127.0.0.1'
        cfg['link']['udp_port'] = 0

        cfg['link']['transport'] = 'usb'
        rx_usb = open_receiver(cfg)
        try:
            self.assertEqual(rx_usb.source_name, 'usb')
            self.assertIn('USB/UDP', rx_usb.description)
        finally:
            rx_usb.close()

        cfg['link']['transport'] = 'auto'
        with contextlib.redirect_stderr(io.StringIO()):
            rx_auto = open_receiver(cfg)
        try:
            self.assertIn('USB/UDP', rx_auto.description)
        finally:
            rx_auto.close()


class LogTest(unittest.TestCase):
    def test_rotation_keeps_size_bounded(self):
        import tempfile
        from esight_log import LogFile
        with tempfile.TemporaryDirectory() as d:
            log = LogFile(Path(d) / 'esight.log', max_bytes=2000, backups=2)
            for i in range(500):
                log.write(f"line {i} " + "x" * 40)
            log.sync()
            names = sorted(p.name for p in Path(d).iterdir())
            self.assertEqual(names, ['esight.log', 'esight.log.1', 'esight.log.2'])
            total = sum(p.stat().st_size for p in Path(d).iterdir())
            self.assertLess(total, 3 * 2200)
            log._f.close()
            self.assertIn('line 499', (Path(d) / 'esight.log').read_text())
            self.assertRegex((Path(d) / 'esight.log').read_text(),
                             r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z mono=\d+\.\d{3} line')

    def test_tee_skips_redraw_lines(self):
        from esight_log import _Tee

        class Sink:
            def __init__(self):
                self.lines = []

            def write(self, line, urgent=False):
                self.lines.append(line)

        sink = Sink()
        tee = _Tee(io.StringIO(), sink)
        tee.write("\rFPS: 3.1 | Detections: 0")
        tee.write("\rFPS: 3.2 | Detections: 1")
        tee.write("\n👤 Person detected → LED 30\n")
        tee.write("\r[LED] ···🔵··· \n")
        tee.write("plain line\n")
        self.assertEqual(sink.lines, ["👤 Person detected → LED 30", "plain line"])


if __name__ == '__main__':
    unittest.main()

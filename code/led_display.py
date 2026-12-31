#!/usr/bin/env python3
"""
LED display driver for E-sight
Owns the LED strip for the life of the process and renders the latest
detections from a single background thread.
"""

import sys
import time
from threading import Thread, Lock, Event

from led_simulator import Color, dim_color


class LEDError(RuntimeError):
    """Raised when the LED strip keeps failing to update"""


class LEDDisplay:
    """
    Renders detected positions on the LED strip without blocking detection.

    The detection loop calls update() with the LED indices seen in a frame.
    Each index stays lit for `duration` seconds after it was last seen, so
    the strip always shows the current scene instead of replaying a backlog.
    """

    def __init__(self, strip, config: dict, max_failures: int = 3, refresh_interval: float = 0.02,
                 clock=time.monotonic):
        self.strip = strip
        self.clock = clock  # The dev simulator passes video time here
        self.led_count = config['led']['count']
        self.duration = config['led']['duration']
        self.target_color = Color(*config['colors']['target'])
        self.neighbor_color = Color(*dim_color(tuple(config['colors']['neighbor']),
                                               config['colors']['neighbor_dimming']))
        self.idle_color = Color(*config['colors'].get('idle', (40, 16, 0)))
        self.idle_led = config.get('link', {}).get('idle_led', 0)
        self.max_failures = max_failures
        self.refresh_interval = refresh_interval

        self._expiry = {}  # LED index -> time it should turn off
        self._lock = Lock()
        self._stop = Event()
        self._thread = Thread(target=self._run, daemon=True)
        self._error = None
        self._shown = None
        self._idle = False
        self._failures = 0

    def start(self):
        """Start the render thread"""
        self._thread.start()

    def update(self, led_indices):
        """
        Mark LEDs as seen in the current frame (non-blocking)

        Args:
            led_indices: LED indices to light up

        Raises:
            LEDError: if the strip has stopped working
        """
        if self._error:
            raise self._error

        until = self.clock() + self.duration
        with self._lock:
            for idx in led_indices:
                if 0 <= idx < self.led_count:
                    self._expiry[idx] = until

    def show_scene(self, led_indices, ttl: float):
        """
        Replace everything shown with this scene (LED node, non-blocking).

        Unlike update(), LEDs that are not in led_indices turn off at once,
        and the ones that are stay lit for ttl seconds unless a newer scene
        replaces them first.

        Raises:
            LEDError: if the strip has stopped working
        """
        if self._error:
            raise self._error

        until = self.clock() + ttl
        with self._lock:
            self._expiry = {idx: until for idx in led_indices if 0 <= idx < self.led_count}

    def clear(self):
        """Turn off every target LED at the next refresh"""
        with self._lock:
            self._expiry = {}

    def set_idle(self, idle: bool):
        """Show or hide the idle marker (no detector connected)"""
        self._idle = idle

    def shown_targets(self) -> list:
        """Target LED indices on the strip right now (as last rendered)"""
        shown = self._shown
        return sorted(shown[0]) if shown else []

    @property
    def failed(self) -> bool:
        return self._error is not None

    def stop(self):
        """Stop the render thread and turn off every LED"""
        self._stop.set()
        if self._thread.is_alive():
            self._thread.join(timeout=2)
        try:
            self._render({})
        except Exception as e:
            print(f"\n❌ Failed to turn off LEDs: {e}", file=sys.stderr)

    def _frame(self, lit: set, idle: bool = False) -> dict:
        """Build the pixel map for a set of lit target LEDs"""
        pixels = {}
        if idle and 0 <= self.idle_led < self.led_count:
            pixels[self.idle_led] = self.idle_color
        for idx in lit:
            for n in (idx - 1, idx + 1):
                if 0 <= n < self.led_count and n not in lit:
                    pixels[n] = self.neighbor_color
        for idx in lit:
            pixels[idx] = self.target_color
        return pixels

    def _render(self, pixels: dict):
        """Write a full frame to the strip"""
        off = Color(0, 0, 0)
        for i in range(self.led_count):
            self.strip.setPixelColor(i, pixels.get(i, off))
        self.strip.show()

    def refresh(self):
        """
        Turn off expired LEDs and write the strip if anything changed.

        The render thread calls this every refresh_interval. The dev
        simulator calls it directly once per video frame instead of start().

        Returns:
            False once the strip has failed max_failures times in a row
        """
        now = self.clock()
        with self._lock:
            self._expiry = {i: t for i, t in self._expiry.items() if t > now}
            lit = set(self._expiry)
        state = (lit, self._idle)

        if state != self._shown:
            try:
                self._render(self._frame(*state))
                self._shown = state
                self._failures = 0
            except Exception as e:
                self._failures += 1
                print(f"\n❌ LED update failed ({self._failures}/{self.max_failures}): {e}",
                      file=sys.stderr)
                if self._failures >= self.max_failures:
                    self._error = LEDError(
                        f"LED strip failed {self._failures} times in a row: {e}")
                    return False
        return True

    def _run(self):
        while not self._stop.is_set():
            if not self.refresh():
                return
            self._stop.wait(self.refresh_interval)


def create_strip(config: dict, test_mode: bool):
    """Initialize LED controller (real or simulated)"""
    if test_mode:
        # Use simulator
        from led_simulator import LEDSimulator
        led_controller = LEDSimulator(
            led_count=config['led']['count'],
            brightness=config['led']['brightness']
        )
        led_controller.begin()
        print("✅ LED Simulator initialized")
        return led_controller
    else:
        # Use real hardware
        try:
            from rpi_ws281x import Adafruit_NeoPixel
            led_controller = Adafruit_NeoPixel(
                config['led']['count'],
                config['led']['pin'],
                config['led']['frequency'],
                config['led']['dma'],
                config['led']['invert'],
                config['led']['brightness'],
                config['led']['channel']
            )
            led_controller.begin()
            print("✅ Hardware LED strip initialized")
            return led_controller
        except ImportError:
            print("❌ rpi_ws281x not available. Install it or use --test mode")
            sys.exit(1)
        except Exception as e:
            print(f"❌ Failed to initialize LED hardware: {e}")
            print("Try running with sudo or check GPIO permissions")
            sys.exit(1)

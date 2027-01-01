#!/usr/bin/env python3
"""
Multi-transport receiver for the detection link (link.transport: "auto").

Listens on multiple receivers at once (typically USB/UDP + BLE) so the phone can
fail over from Bluetooth LE to a USB cable seamlessly without restarting the Pi
LED node. Forwards Pi status to every child receiver and records which transport
delivered the latest message.
"""

import time
from typing import List, Optional, Sequence, Tuple


class MultiReceiver:
    """Polls several detection-link receivers and forwards status replies to all of them"""

    def __init__(self, receivers: Sequence[Tuple[str, object]]):
        if not receivers:
            raise ValueError("MultiReceiver needs at least one receiver")
        self.receivers: List[Tuple[str, object]] = list(receivers)
        self.active_transport: str = 'none'
        self.description = " + ".join(getattr(rx, 'description', name) for name, rx in self.receivers)

    def recv(self, timeout: float) -> Optional[bytes]:
        """Wait up to timeout seconds for a message from any receiver"""
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            for name, rx in self.receivers:
                data = rx.recv(0.0)
                if data is not None:
                    self.active_transport = name
                    return data
            rem = deadline - time.monotonic()
            if rem <= 0.0:
                return None
            # Let the first receiver block briefly (typically the UDP socket) instead of busy-waiting
            first_name, first_rx = self.receivers[0]
            data = first_rx.recv(min(rem, 0.005))
            if data is not None:
                self.active_transport = first_name
                return data

    def send_status(self, data: bytes):
        """Send Pi status to every configured receiver"""
        for _, rx in self.receivers:
            try:
                rx.send_status(data)
            except Exception:
                pass

    def close(self):
        for _, rx in self.receivers:
            try:
                rx.close()
            except Exception:
                pass

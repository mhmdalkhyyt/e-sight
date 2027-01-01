#!/usr/bin/env python3
"""UDP transport for the detection link (development: PC simulator or phone on the LAN)"""

import socket
import time
from typing import Optional, Tuple

from .protocol import HEADER, MAX_SIZE, STATUS_TYPE, UDP_PORT, ProtocolError, Status, decode_status

# 4-byte probe sent by the phone over USB tethering broadcast to discover the Pi's IP
DISCOVERY_PING = b'ESIG'


class UdpReceiver:
    """Receives scene messages on a UDP port, echoes headers back, and answers ESIG discovery pings"""

    def __init__(self, host: str = '0.0.0.0', port: int = UDP_PORT, echo: bool = True,
                 label: str = 'UDP', source_name: str = 'udp'):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((host, port))
        self.echo = echo
        self.peer = None  # last sender; status goes back there
        self._last_status: Optional[bytes] = None
        self.source_name = source_name
        self.description = f"{label} {host}:{port}"

    def recv(self, timeout: float) -> Optional[bytes]:
        """Wait up to timeout seconds for one scene message; answers ESIG discovery pings transparently"""
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            rem = 0.0 if timeout <= 0.0 else max(0.0, deadline - time.monotonic())
            self.sock.settimeout(rem)
            try:
                data, addr = self.sock.recvfrom(MAX_SIZE + 64)  # oversize datagrams fail decode
            except (socket.timeout, BlockingIOError):
                return None
            except ConnectionResetError:  # Windows reports an earlier echo to a closed port here
                if timeout <= 0.0 or time.monotonic() >= deadline:
                    return None
                continue
            if data == DISCOVERY_PING:
                if self.peer is None:
                    self.peer = addr
                try:
                    self.sock.sendto(self._last_status or DISCOVERY_PING, addr)
                except OSError:
                    pass
                if timeout <= 0.0 or time.monotonic() >= deadline:
                    return None
                continue
            self.peer = addr
            if self.echo and len(data) >= HEADER.size:
                try:
                    self.sock.sendto(data[:HEADER.size], addr)
                except OSError:
                    pass
            return data

    def send_status(self, data: bytes):
        """Cache and send a Pi status message to the last sender, if any"""
        self._last_status = data
        if self.peer is not None:
            try:
                self.sock.sendto(data, self.peer)
            except OSError:
                pass

    def close(self):
        self.sock.close()


class UdpSender:
    """Sends scene messages to an LED node and reads its status replies"""

    def __init__(self, target: str, default_port: int = UDP_PORT):
        self.addr = parse_address(target, default_port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setblocking(False)
        self.status = None  # latest Status from the node
        self.status_time = None  # time.monotonic() when it arrived

    def poll_status(self) -> Optional[Status]:
        """Read waiting replies without blocking; keep the newest status, drop echoes"""
        import time
        while True:
            try:
                data = self.sock.recv(256)
            except (BlockingIOError, ConnectionResetError, OSError):
                return self.status
            if data and data[0] == STATUS_TYPE:
                try:
                    self.status = decode_status(data)
                    self.status_time = time.monotonic()
                except ProtocolError:
                    pass

    def send(self, data: bytes):
        try:
            self.sock.sendto(data, self.addr)
        except OSError:
            pass  # the node may not be up yet; the next message tries again

    def close(self):
        self.sock.close()


def parse_address(target: str, default_port: int = UDP_PORT) -> Tuple[str, int]:
    """'192.168.1.20', '192.168.1.20:5005' or ':5005' -> (host, port)"""
    host, _, port = target.rpartition(':') if ':' in target else (target, '', '')
    return (host or '127.0.0.1', int(port) if port else default_port)

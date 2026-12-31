#!/usr/bin/env python3
"""UDP transport for the detection link (development: PC simulator or phone on the LAN)"""

import socket
from typing import Optional, Tuple

from .protocol import HEADER, MAX_SIZE, UDP_PORT


class UdpReceiver:
    """Receives scene messages on a UDP port and echoes each header back to its sender"""

    def __init__(self, host: str = '0.0.0.0', port: int = UDP_PORT, echo: bool = True):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((host, port))
        self.echo = echo
        self.description = f"UDP {host}:{port}"

    def recv(self, timeout: float) -> Optional[bytes]:
        """Wait up to timeout seconds for one message; None if nothing arrived"""
        self.sock.settimeout(timeout)
        try:
            data, addr = self.sock.recvfrom(MAX_SIZE + 64)  # oversize datagrams fail decode
        except (socket.timeout, BlockingIOError):
            return None
        except ConnectionResetError:  # Windows reports an earlier echo to a closed port here
            return None
        if self.echo and len(data) >= HEADER.size:
            try:
                self.sock.sendto(data[:HEADER.size], addr)
            except OSError:
                pass
        return data

    def close(self):
        self.sock.close()


class UdpSender:
    """Sends scene messages to an LED node; ignores echoes"""

    def __init__(self, target: str, default_port: int = UDP_PORT):
        self.addr = parse_address(target, default_port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)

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

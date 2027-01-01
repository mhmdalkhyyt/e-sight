#!/usr/bin/env python3
"""
Bluetooth Low Energy transport for the detection link (in the car).

The Pi is a GATT peripheral advertising BLE_NAME and BLE_SERVICE_UUID. The
phone writes each scene message, without response, to the scene
characteristic; the Pi notifies the 6-byte header back on the echo
characteristic so the phone can measure round-trip delay.

Needs BlueZ and the optional `bless` package (pip install bless). Nothing
imports this module unless link.transport is "ble", so the LED node still
runs on a PC without Bluetooth.

NOT YET RUN ON A REAL PI: written against the bless 0.2 API.
"""

import asyncio
import queue
import threading
from typing import Optional

from .protocol import (BLE_ECHO_UUID, BLE_NAME, BLE_SCENE_UUID, BLE_SERVICE_UUID, BLE_STATUS_UUID,
                       HEADER, STATUS)


class BleReceiver:
    """GATT server that hands each written scene message to recv()"""

    def __init__(self, name: str = BLE_NAME, echo: bool = True, start_timeout: float = 15.0):
        try:
            import bless  # noqa: F401
        except ImportError as e:
            raise RuntimeError("link.transport is 'ble' but the 'bless' package is not installed "
                               "(pip install bless) or BlueZ is missing") from e
        self.name = name
        self.echo = echo
        self.source_name = 'ble'
        self.description = f"BLE '{name}' service {BLE_SERVICE_UUID}"
        self._queue = queue.Queue(maxsize=64)
        self._loop = asyncio.new_event_loop()
        self._server = None
        self._ready = threading.Event()
        self._error = None
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()
        if not self._ready.wait(start_timeout):
            raise RuntimeError("BLE server did not start (is bluetoothd running?)")
        if self._error:
            raise RuntimeError(f"BLE server failed to start: {self._error}") from self._error

    def _run(self):
        asyncio.set_event_loop(self._loop)
        try:
            self._loop.run_until_complete(self._start())
        except Exception as e:  # report to the constructor
            self._error = e
            self._ready.set()
            return
        self._ready.set()
        self._loop.run_forever()

    async def _start(self):
        from bless import BlessServer, GATTAttributePermissions, GATTCharacteristicProperties

        server = BlessServer(name=self.name, loop=self._loop)
        server.read_request_func = lambda characteristic, **kw: characteristic.value
        server.write_request_func = self._on_write
        await server.add_new_service(BLE_SERVICE_UUID)
        await server.add_new_characteristic(
            BLE_SERVICE_UUID, BLE_SCENE_UUID,
            GATTCharacteristicProperties.write_without_response | GATTCharacteristicProperties.write,
            None, GATTAttributePermissions.writeable)
        await server.add_new_characteristic(
            BLE_SERVICE_UUID, BLE_ECHO_UUID,
            GATTCharacteristicProperties.notify | GATTCharacteristicProperties.read,
            bytearray(HEADER.size), GATTAttributePermissions.readable)
        await server.add_new_characteristic(
            BLE_SERVICE_UUID, BLE_STATUS_UUID,
            GATTCharacteristicProperties.notify | GATTCharacteristicProperties.read,
            bytearray(STATUS.size), GATTAttributePermissions.readable)
        await server.start()
        self._server = server

    def _on_write(self, characteristic, value, **kwargs):
        """Called on the BLE thread for every write"""
        if str(characteristic.uuid).lower() != BLE_SCENE_UUID:
            return
        data = bytes(value)
        try:
            self._queue.put_nowait(data)
        except queue.Full:  # the node is stuck; newest data matters most
            try:
                self._queue.get_nowait()
            except queue.Empty:
                pass
            self._queue.put_nowait(data)
        if self.echo and len(data) >= HEADER.size:
            echo = self._server.get_characteristic(BLE_ECHO_UUID)
            echo.value = bytearray(data[:HEADER.size])
            self._server.update_value(BLE_SERVICE_UUID, BLE_ECHO_UUID)

    def send_status(self, data: bytes):
        """Publish a Pi status message on the status characteristic (notify + read)"""
        if self._server is None:
            return

        def publish():
            try:
                self._server.get_characteristic(BLE_STATUS_UUID).value = bytearray(data)
                self._server.update_value(BLE_SERVICE_UUID, BLE_STATUS_UUID)
            except Exception:
                pass  # nobody subscribed, or the adapter went away; the next second tries again

        self._loop.call_soon_threadsafe(publish)

    def recv(self, timeout: float) -> Optional[bytes]:
        """Wait up to timeout seconds for one message; None if nothing arrived"""
        try:
            return self._queue.get(timeout=timeout)
        except queue.Empty:
            return None

    def close(self):
        if self._server is not None:
            fut = asyncio.run_coroutine_threadsafe(self._server.stop(), self._loop)
            try:
                fut.result(timeout=5)
            except Exception:
                pass
        self._loop.call_soon_threadsafe(self._loop.stop)

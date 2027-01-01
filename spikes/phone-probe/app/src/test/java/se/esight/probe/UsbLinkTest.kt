package se.esight.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class UsbLinkTest {

    @Test fun usbInterfaceNameMatching() {
        assertTrue(UsbLink.isUsbInterfaceName("rndis0"))
        assertTrue(UsbLink.isUsbInterfaceName("ncm0"))
        assertTrue(UsbLink.isUsbInterfaceName("usb0"))
        assertTrue(UsbLink.isUsbInterfaceName("RNDIS1"))
        assertFalse(UsbLink.isUsbInterfaceName("wlan0"))
        assertFalse(UsbLink.isUsbInterfaceName("rmnet_data0"))
        assertFalse(UsbLink.isUsbInterfaceName("lo"))
        assertFalse(UsbLink.isUsbInterfaceName("eth0"))
    }

    @Test fun usbLinkDiscoveryEchoAndStatusLoopback() {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 100
        val port = server.localPort

        // Minimal 28-byte status v1 packet matching code/link/protocol.py
        val statusPacket = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte()) // type
            put(0x01.toByte()) // flags: link up
            putShort(7)        // last_seq
            putShort(300)      // rx_rate = 30.0
            putShort(0)        // lost
            putShort(0)        // stale
            putShort(0)        // invalid
            putShort(485)      // cpu_temp = 48.5 C
            put(1.toByte())    // lit_targets
            putInt(1234)       // uptime_s
            put(60.toByte())   // led_count
            put(1.toByte())    // lit bitmap: LED 0
        }.array()

        val running = AtomicBoolean(true)
        val receivedScenes = ArrayList<ByteArray>()
        val serverThread = Thread {
            val buf = ByteArray(128)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get()) {
                try {
                    pkt.length = buf.size
                    server.receive(pkt)
                    val data = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    if (data.contentEquals(UsbLink.DISCOVERY_PING)) {
                        server.send(DatagramPacket(statusPacket, statusPacket.size, pkt.socketAddress))
                    } else if (data.size >= 6) {
                        synchronized(receivedScenes) { receivedScenes.add(data) }
                        server.send(DatagramPacket(data, 6, pkt.socketAddress))
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Throwable) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        val logs = ArrayList<String>()
        val usb = UsbLink(
            log = { synchronized(logs) { logs.add(it) } },
            port = port,
            fixedTarget = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
            clockNs = { System.nanoTime() },
        )
        try {
            usb.start()
            val deadline = System.currentTimeMillis() + 3000
            while (usb.state != "connected" && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals("connected", usb.state)
            assertNotNull(usb.piStatus)
            assertEquals(60, usb.piStatus?.ledCount)
            assertEquals(7, usb.piStatus?.lastSeq)

            val targets = listOf(WireTarget(1, -120, 4, 200))
            assertTrue(usb.sendWithSeq(100, targets, test = false))
            assertTrue(usb.sendWithSeq(101, targets, test = false))

            val echoDeadline = System.currentTimeMillis() + 2000
            while (usb.snapshot(false).echoed < 2 && System.currentTimeMillis() < echoDeadline) {
                Thread.sleep(20)
            }
            val snap = usb.snapshot(false)
            assertEquals("usb", snap.transport)
            assertEquals(2L, snap.sent)
            assertEquals(2L, snap.echoed)
            assertEquals(0L, snap.lost)
            assertFalse(snap.rttP50.isNaN())
            assertEquals(2, synchronized(receivedScenes) { receivedScenes.size })
        } finally {
            usb.stop()
            running.set(false)
            server.close()
            serverThread.join(1000)
        }
    }

    @Test fun autoLinkPolicyFailoverOnBleDisconnectAndStickyOnUsb() {
        val p = AutoLinkPolicy()
        val usbUp = BleStats(state = "connected", transport = "usb")
        val usbDown = BleStats(state = "waiting for USB tethering", transport = "usb")
        val bleDown = BleStats(state = "reconnecting", transport = "ble")
        val bleUp = BleStats(state = "connected", transport = "ble", rttP95 = 25f)

        // BLE down for 1 s: not yet
        assertNull(p.evaluate(1000L, bleDown, usbUp))
        assertEquals("ble", p.active)
        assertNull(p.evaluate(2500L, bleDown, usbUp))
        assertEquals("ble", p.active)

        // BLE down for 2 s total -> fail over to USB
        val ev = p.evaluate(3000L, bleDown, usbUp)
        assertNotNull(ev)
        assertEquals("ble", ev!!.from)
        assertEquals("usb", ev.to)
        assertTrue(ev.reason.contains("ble_down"))
        assertEquals("usb", p.active)
        assertEquals(1, p.fallbacks)

        // Sticky on USB even if BLE reconnects while USB is healthy
        assertNull(p.evaluate(4000L, bleUp, usbUp))
        assertEquals("usb", p.active)

        // USB unplugged while BLE is up -> switch back to BLE
        val back = p.evaluate(5000L, bleUp, usbDown)
        assertNotNull(back)
        assertEquals("usb", back!!.from)
        assertEquals("ble", back.to)
        assertEquals("ble", p.active)
    }

    @Test fun autoLinkPolicyFailoverOnHighRtt() {
        val p = AutoLinkPolicy()
        val usbUp = BleStats(state = "connected", transport = "usb")
        val bleSlow = BleStats(state = "connected", sent = 30, echoed = 30, rttP95 = 95f, transport = "ble")

        // One slow window is not enough
        assertNull(p.evaluate(1000L, bleSlow, usbUp))
        assertEquals("ble", p.active)

        // Second consecutive slow window triggers fallback
        val ev = p.evaluate(2000L, bleSlow.copy(sent = 60, echoed = 60, rttP95 = 110f), usbUp)
        assertNotNull(ev)
        assertEquals("usb", ev!!.to)
        assertTrue(ev.reason.contains("ble_rtt95"))
        assertEquals("usb", p.active)
        assertEquals(1, p.fallbacks)
    }

    @Test fun autoLinkPolicyFailoverOnPacketLoss() {
        val p = AutoLinkPolicy()
        val usbUp = BleStats(state = "connected", transport = "usb")

        // Window 1: 20 sent, 2 lost (10% loss) -> 1 bad window
        assertNull(p.evaluate(1000L, BleStats(state = "connected", sent = 20, lost = 2, rttP95 = 30f), usbUp))
        assertEquals("ble", p.active)

        // Window 2: 20 more sent, 2 more lost (10% loss) -> triggers fallback
        val ev = p.evaluate(2000L, BleStats(state = "connected", sent = 40, lost = 4, rttP95 = 30f), usbUp)
        assertNotNull(ev)
        assertEquals("usb", ev!!.to)
        assertTrue(ev.reason.contains("ble_loss"))
        assertEquals("usb", p.active)
    }
}

package se.esight.probe

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Wired USB cable link over Android USB tethering (UDP on port 5005, zero manual IP setup).
 *
 * When the phone is plugged into the Raspberry Pi 3B+ with USB tethering on, Android brings up a
 * local USB network interface (`rndis0` / `ncm0` / `usb0`). This link binds a UDP socket to that
 * interface, broadcasts a 4-byte `ESIG` discovery ping to its subnet broadcast address until the
 * Pi answers with its status packet (or `ESIG`), locks onto the Pi's unicast IP, and streams the
 * same binary detection-link scenes, echoes, and 1 Hz Pi status as Bluetooth LE.
 */
class UsbLink(
    private val log: (String) -> Unit,
    private val port: Int = DEFAULT_PORT,
    private val fixedTarget: InetSocketAddress? = null,
    private val clockNs: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val findInterface: () -> UsbNet? = { findUsbNet() },
) : PiLink {

    data class UsbNet(val ifName: String, val localAddr: InetAddress, val broadcastAddr: InetAddress?)

    companion object {
        const val DEFAULT_PORT = 5005
        const val PROBE_INTERVAL_MS = 500L
        const val STALE_AFTER_MS = 2000L
        const val IFACE_CHECK_MS = 2000L
        private const val STATUS_TYPE: Byte = 0x81.toByte()
        val DISCOVERY_PING: ByteArray = byteArrayOf('E'.code.toByte(), 'S'.code.toByte(), 'I'.code.toByte(), 'G'.code.toByte())

        /** True if a Linux/Android network interface name is a USB tethering interface. */
        fun isUsbInterfaceName(name: String): Boolean {
            val n = name.lowercase()
            return n.startsWith("rndis") || n.startsWith("ncm") || n.startsWith("usb")
        }

        /** Find an active IPv4 USB tethering interface on this device, or null if USB tethering is off. */
        fun findUsbNet(): UsbNet? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback || !isUsbInterfaceName(iface.name)) continue
                    for (ia in iface.interfaceAddresses) {
                        val addr = ia.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return UsbNet(iface.name, addr, ia.broadcast)
                        }
                    }
                }
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    override val transportName: String = "usb"
    @Volatile override var state: String = "off"; private set
    @Volatile override var hasStatus: Boolean = false; private set
    @Volatile override var piStatus: PiStatus? = null; private set
    @Volatile override var piStatusAtNs: Long = 0L; private set
    @Volatile var peerAddress: String = ""; private set

    @Volatile private var active = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var piAddr: InetSocketAddress? = null
    @Volatile private var lastRxNs = 0L
    private var worker: Thread? = null

    private val lock = Any()
    private val sendLock = Any()
    private var seq = 0
    private val sentAt = LongArray(65536)
    private var sent = 0L
    private var echoed = 0L
    private var lost = 0L
    private var busy = 0L
    private var disconnects = 0
    private val rtts = ArrayList<Float>()

    override val currentSeq: Int get() = synchronized(lock) { seq }

    override fun start() {
        if (active) return
        active = true
        state = if (fixedTarget != null) "searching USB Pi" else "waiting for USB tethering"
        worker = Thread({ runLoop() }, "usb-link").apply { isDaemon = true; start() }
    }

    override fun stop() {
        active = false
        val s = sock; sock = null
        try { s?.close() } catch (_: Throwable) {}
        try { worker?.join(1000) } catch (_: Throwable) {}
        worker = null
        piAddr = null
        peerAddress = ""
        piStatus = null
        state = "off"
    }

    private fun runLoop() {
        var lastLoggedState = ""
        fun noteState(newState: String, msg: String? = null) {
            state = newState
            if (msg != null && newState != lastLoggedState) {
                lastLoggedState = newState
                log(msg)
            }
        }

        while (active) {
            val fixed = fixedTarget
            val net = if (fixed == null) findInterface() else null
            if (fixed == null && net == null) {
                noteState("waiting for USB tethering", "USB: waiting for Android USB tethering interface (rndis/ncm/usb)")
                sleepQuiet(500)
                continue
            }

            val socket = try {
                if (fixed != null) DatagramSocket()
                else DatagramSocket(InetSocketAddress(net!!.localAddr, 0))
            } catch (t: Throwable) {
                noteState("USB socket error", "USB: could not open socket on ${net?.ifName ?: "default"}: ${t.message}")
                sleepQuiet(1000)
                continue
            }
            try {
                socket.broadcast = true
                socket.soTimeout = 250
                sock = socket
                val probeTarget = fixed ?: InetSocketAddress(
                    net!!.broadcastAddr ?: InetAddress.getByName("255.255.255.255"),
                    port,
                )
                noteState(
                    "searching USB Pi",
                    if (fixed != null) "USB: probing fixed Pi target ${fixed.address.hostAddress}:${fixed.port}"
                    else "USB: interface ${net!!.ifName} (${net.localAddr.hostAddress}), probing ${probeTarget.address.hostAddress}:$port",
                )
                var lastProbeNs = 0L
                var lastIfaceCheckNs = clockNs()
                val buf = ByteArray(256)
                val pkt = DatagramPacket(buf, buf.size)

                while (active) {
                    val now = clockNs()
                    val target = piAddr
                    if (target == null) {
                        if (now - lastProbeNs >= PROBE_INTERVAL_MS * 1_000_000L) {
                            lastProbeNs = now
                            sendRaw(socket, DISCOVERY_PING, probeTarget)
                        }
                    } else if (now - lastRxNs > STALE_AFTER_MS * 1_000_000L) {
                        disconnects++
                        piAddr = null
                        peerAddress = ""
                        piStatus = null
                        state = "searching USB Pi"
                        lastLoggedState = state
                        log("USB disconnected (no reply for ${STALE_AFTER_MS} ms), link seq=$currentSeq")
                        lastProbeNs = 0L
                    }

                    if (fixed == null && now - lastIfaceCheckNs >= IFACE_CHECK_MS * 1_000_000L) {
                        lastIfaceCheckNs = now
                        val cur = findInterface()
                        if (cur == null || cur.localAddr != net!!.localAddr) {
                            if (piAddr != null) disconnects++
                            piAddr = null
                            peerAddress = ""
                            piStatus = null
                            log("USB tethering interface ${net!!.ifName} lost, link seq=$currentSeq")
                            break
                        }
                    }

                    try {
                        pkt.length = buf.size
                        socket.receive(pkt)
                        handlePacket(pkt)
                    } catch (_: SocketTimeoutException) {
                        // normal wake-up for discovery/timeout checks
                    } catch (t: Throwable) {
                        if (active) {
                            if (piAddr != null) disconnects++
                            piAddr = null
                            peerAddress = ""
                            piStatus = null
                            log("USB receive error (${t.javaClass.simpleName}: ${t.message}), link seq=$currentSeq")
                        }
                        break
                    }
                }
            } finally {
                if (sock === socket) sock = null
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun handlePacket(pkt: DatagramPacket) {
        val len = pkt.length
        if (len <= 0) return
        val data = pkt.data.copyOfRange(pkt.offset, pkt.offset + len)
        val now = clockNs()
        lastRxNs = now

        val sender = InetSocketAddress(pkt.address, pkt.port)
        val isPingAck = len == DISCOVERY_PING.size && data.contentEquals(DISCOVERY_PING)
        val isStatus = len >= 28 && data[0] == STATUS_TYPE
        val echoS = if (!isPingAck && !isStatus && len >= 6) Protocol.echoSeq(data) else -1

        if (isPingAck || isStatus || echoS >= 0) {
            if (piAddr == null) {
                piAddr = sender
                peerAddress = "${pkt.address.hostAddress}:${pkt.port}"
                hasStatus = true
                state = "connected"
                log("USB connected to Pi at $peerAddress, link seq=$currentSeq")
            }
        }

        if (isStatus) {
            Protocol.decodeStatus(data)?.let {
                piStatus = it
                piStatusAtNs = now
                hasStatus = true
            }
        } else if (echoS >= 0) {
            synchronized(lock) {
                val t = sentAt[echoS]
                if (t != 0L) {
                    sentAt[echoS] = 0L
                    echoed++
                    rtts.add((now - t) / 1e6f)
                }
            }
        }
    }

    private fun sendRaw(socket: DatagramSocket, bytes: ByteArray, dst: InetSocketAddress): Boolean {
        return try {
            synchronized(sendLock) {
                socket.send(DatagramPacket(bytes, bytes.size, dst))
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun send(targets: List<WireTarget>, test: Boolean): Boolean {
        val s: Int
        synchronized(lock) { s = seq; seq = (seq + 1) and 0xFFFF }
        return sendWithSeq(s, targets, test)
    }

    override fun sendWithSeq(seq: Int, targets: List<WireTarget>, test: Boolean): Boolean {
        val socket = sock ?: return false
        val target = piAddr ?: return false
        if (!active || state != "connected") return false
        val s = seq and 0xFFFF
        synchronized(lock) { this.seq = (s + 1) and 0xFFFF }
        val bytes = Protocol.encodeScene(s, BleLink.TTL_MS, LinkWire.flags(test), targets, LinkWire.version)
        val now = clockNs()
        synchronized(lock) { sentAt[s] = now }
        val ok = sendRaw(socket, bytes, target)
        synchronized(lock) {
            if (ok) sent++ else { busy++; sentAt[s] = 0L }
        }
        return ok
    }

    override fun snapshot(resetWindow: Boolean): BleStats {
        val now = clockNs()
        synchronized(lock) {
            for (i in sentAt.indices) {
                val t = sentAt[i]
                if (t != 0L && now - t > BleLink.LOST_AFTER_MS * 1_000_000L) {
                    sentAt[i] = 0L
                    lost++
                }
            }
            val sorted = rtts.sorted()
            fun pct(p: Float) = if (sorted.isEmpty()) Float.NaN else sorted[minOf(sorted.size - 1, (p * sorted.size).toInt())]
            val st = BleStats(
                state = state, sent = sent, echoed = echoed, lost = lost, busy = busy,
                rttP50 = pct(0.5f), rttP95 = pct(0.95f),
                rttMax = if (sorted.isEmpty()) Float.NaN else sorted.last(),
                disconnects = disconnects, mtu = 0,
                transport = if (state == "off") "off" else "usb",
                peer = peerAddress,
                usbState = state,
            )
            if (resetWindow) rtts.clear()
            return st
        }
    }

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }
}

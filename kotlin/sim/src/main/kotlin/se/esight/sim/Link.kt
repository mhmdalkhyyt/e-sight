package se.esight.sim

import se.esight.core.Protocol
import se.esight.core.WireTarget
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Sends each frame's people to an LED node (the Pi program, led_node.py) as detection-link
 * messages over UDP, like the phone does over Bluetooth. Same encoder as the phone (core Protocol).
 */
class LinkSender(host: String, private val port: Int, private val ttlMs: Int, private val version: Int = Protocol.VERSION) : AutoCloseable {
    private val socket = DatagramSocket()
    private val addr = InetAddress.getByName(host)
    private var seq = 0

    /** Sends one scene; returns its sequence number. */
    fun send(targets: List<WireTarget>, overflow: Boolean = false): Int {
        val s = seq
        val bytes = Protocol.encodeScene(s, ttlMs, if (overflow) Protocol.FLAG_OVERFLOW else 0, targets, version)
        seq = (seq + 1) and 0xFFFF
        try { socket.send(DatagramPacket(bytes, bytes.size, addr, port)) } catch (_: Exception) { /* node not running: keep playing */ }
        return s
    }

    override fun close() = socket.close()
}

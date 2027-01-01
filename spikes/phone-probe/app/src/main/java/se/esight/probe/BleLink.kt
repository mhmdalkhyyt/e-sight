package se.esight.probe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.UUID

/**
 * Bluetooth LE link test (spike S2). The phone is the central and writes detection-link v1
 * messages without response to the Pi's scene characteristic; the Pi notifies the 6-byte header
 * back on the echo characteristic, and the phone matches the sequence number to measure the round
 * trip. Reconnects by itself when the link drops.
 */
@SuppressLint("MissingPermission") // permissions are requested by MainActivity before start
class BleLink(private val context: Context, private val log: (String) -> Unit) : PiLink {

    companion object {
        val SERVICE: UUID = UUID.fromString("6e5e0000-c1a5-4b2e-9f1d-3a7c2e8d5b10")
        val SCENE: UUID = UUID.fromString("6e5e0001-c1a5-4b2e-9f1d-3a7c2e8d5b10")
        val ECHO: UUID = UUID.fromString("6e5e0002-c1a5-4b2e-9f1d-3a7c2e8d5b10")
        val STATUS: UUID = UUID.fromString("6e5e0003-c1a5-4b2e-9f1d-3a7c2e8d5b10")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val TTL_MS = 300
        const val LOST_AFTER_MS = 1000L
    }

    private val thread = HandlerThread("ble").also { it.start() }
    private val handler = Handler(thread.looper)
    private val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var scene: BluetoothGattCharacteristic? = null
    @Volatile private var ready = false
    @Volatile private var active = false
    private var scanning = false

    override val transportName: String = "ble"
    @Volatile override var state = "off"; private set
    @Volatile var mtu = 23; private set
    private var seq = 0
    private val sentAt = LongArray(65536) // seq -> send time (ns), 0 = none pending
    private val lock = Any()
    private var sent = 0L
    private var echoed = 0L
    private var lost = 0L
    private var busy = 0L
    private var disconnects = 0
    private val rtts = ArrayList<Float>() // ms, current window

    override fun start() {
        active = true
        handler.post { startScan() }
    }

    override fun stop() {
        active = false
        handler.post {
            stopScan()
            gatt?.disconnect(); gatt?.close(); gatt = null
            ready = false; state = "off"
        }
        thread.quitSafely()
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post {
                if (!scanning || gatt != null) return@post
                stopScan()
                state = "connecting"
                log("BLE found ${result.device.address} rssi ${result.rssi}, connecting")
                gatt = result.device.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            log("BLE scan failed $errorCode, retrying")
            scanning = false
            handler.postDelayed({ startScan() }, 2000)
        }
    }

    private fun startScan() {
        if (!active || scanning || gatt != null) return
        if (adapter == null || !adapter.isEnabled) {
            state = "bluetooth off"
            handler.postDelayed({ startScan() }, 2000)
            return
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        adapter.bluetoothLeScanner.startScan(listOf(filter), settings, scanCb)
        scanning = true
        state = "scanning"
    }

    private fun stopScan() {
        if (scanning) {
            try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Throwable) {}
            scanning = false
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    state = "connected, setting up"
                    log("BLE connected (status $status)")
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    g.requestMtu(247)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (ready) disconnects++
                    ready = false; scene = null; piStatus = null
                    log("BLE disconnected (status $status), link seq=$seq")
                    g.close()
                    if (gatt === g) gatt = null
                    state = "reconnecting"
                    if (active) handler.postDelayed({ startScan() }, 500)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            handler.post {
                mtu = newMtu
                log("BLE MTU $newMtu")
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                val svc = g.getService(SERVICE)
                val sc = svc?.getCharacteristic(SCENE)
                if (sc == null) {
                    log("BLE: e-sight service not found, disconnecting")
                    g.disconnect(); return@post
                }
                scene = sc
                // Descriptor writes must go one at a time: echo first, then Pi status.
                pendingSubs.clear()
                svc.getCharacteristic(ECHO)?.let { pendingSubs.add(it) } ?: log("BLE: no echo characteristic, no delay numbers")
                svc.getCharacteristic(STATUS)?.let { pendingSubs.add(it) } ?: log("BLE: no Pi status characteristic (spike or old Pi software)")
                hasStatus = svc.getCharacteristic(STATUS) != null
                subscribeNext(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) log("BLE: subscribe to ${d.characteristic.uuid} failed ($status)")
                subscribeNext(g)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            when (ch.uuid) {
                ECHO -> {
                    val now = SystemClock.elapsedRealtimeNanos()
                    val s = Protocol.echoSeq(value)
                    if (s < 0) return
                    synchronized(lock) {
                        val t = sentAt[s]
                        if (t != 0L) {
                            sentAt[s] = 0L
                            echoed++
                            rtts.add((now - t) / 1e6f)
                        }
                    }
                }
                STATUS -> Protocol.decodeStatus(value)?.let {
                    piStatus = it
                    piStatusAtNs = SystemClock.elapsedRealtimeNanos()
                }
            }
        }
    }

    private val pendingSubs = ArrayList<BluetoothGattCharacteristic>()
    @Volatile override var hasStatus = false; private set
    @Volatile override var piStatus: PiStatus? = null; private set
    @Volatile override var piStatusAtNs = 0L; private set

    private fun subscribeNext(g: BluetoothGatt) {
        while (pendingSubs.isNotEmpty()) {
            val ch = pendingSubs.removeAt(0)
            g.setCharacteristicNotification(ch, true)
            val d = ch.getDescriptor(CCCD) ?: continue
            if (g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS) return
            log("BLE: could not subscribe to ${ch.uuid}")
        }
        if (!ready) markReady(if (hasStatus) "echo and Pi status on" else "echo on")
    }

    private fun markReady(note: String) {
        ready = true
        state = "connected"
        log("BLE ready ($note), MTU $mtu, link seq=$seq")
    }

    /** Next sequence number to send; logged so phone and Pi logs can be matched on it. */
    override val currentSeq: Int get() = synchronized(lock) { seq }

    /** Send one v1 scene message. Returns false if not connected or the Bluetooth stack was busy. */
    override fun send(targets: List<WireTarget>, test: Boolean): Boolean {
        val s: Int
        synchronized(lock) { s = seq; seq = (seq + 1) and 0xFFFF }
        return sendWithSeq(s, targets, test)
    }

    override fun sendWithSeq(seq: Int, targets: List<WireTarget>, test: Boolean): Boolean {
        val g = gatt ?: return false
        val ch = scene ?: return false
        if (!ready) return false
        val s = seq and 0xFFFF
        synchronized(lock) { this.seq = (s + 1) and 0xFFFF }
        val bytes = Protocol.encodeScene(s, TTL_MS, LinkWire.flags(test), targets, LinkWire.version)
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(lock) { sentAt[s] = now }
        val rc = try {
            g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        } catch (t: Throwable) { -1 }
        synchronized(lock) {
            if (rc == BluetoothStatusCodes.SUCCESS) sent++ else { busy++; sentAt[s] = 0L }
        }
        return rc == BluetoothStatusCodes.SUCCESS
    }

    /** Count messages with no echo after [LOST_AFTER_MS] as lost, and return stats for the last window. */
    override fun snapshot(resetWindow: Boolean): BleStats {
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(lock) {
            for (i in sentAt.indices) {
                val t = sentAt[i]
                if (t != 0L && now - t > LOST_AFTER_MS * 1_000_000) { sentAt[i] = 0L; lost++ }
            }
            val sorted = rtts.sorted()
            fun pct(p: Float) = if (sorted.isEmpty()) Float.NaN else sorted[minOf(sorted.size - 1, (p * sorted.size).toInt())]
            val st = BleStats(
                state = state, sent = sent, echoed = echoed, lost = lost, busy = busy,
                rttP50 = pct(0.5f), rttP95 = pct(0.95f),
                rttMax = if (sorted.isEmpty()) Float.NaN else sorted.last(),
                disconnects = disconnects, mtu = mtu,
                transport = if (state == "off") "off" else "ble",
                bleState = state,
            )
            if (resetWindow) rtts.clear()
            return st
        }
    }
}

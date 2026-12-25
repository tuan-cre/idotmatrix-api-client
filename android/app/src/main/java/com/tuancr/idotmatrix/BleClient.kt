package com.tuancr.idotmatrix

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Talks to the display over BLE. This is the Android port of the connection logic of
 * `ConnectionManager` in the Python library:
 *
 * - devices advertise as `IDM-<6 hex digits>`, no pairing;
 * - everything is written to characteristic fa02, notifications arrive on fa03;
 * - uploads are sent in 4096-byte chunks and the next chunk waits for the device's
 *   acknowledgement (see `docs/DEVICE-PROTOCOL.md` — sending early makes the panel drop
 *   data, stutter, or reject the upload);
 * - the official app writes 509-byte packets 20 ms apart and with response; we do the same,
 *   within the negotiated MTU.
 *
 * All `send*`/`request*` functions block until the device answered or a timeout hit, so call
 * them from [io] (or any background thread), never from the main thread. Listener callbacks
 * are always delivered on the main thread.
 */
class BleClient(private val context: Context) {

    interface Listener {
        fun onStatus(message: String)
        fun onDevicesFound(devices: List<BluetoothDevice>)
        fun onConnected(device: BluetoothDevice)
        fun onDisconnected(reason: String)
    }

    @Volatile
    var listener: Listener? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Single thread for all blocking GATT work, so writes/ack waits never interleave. */
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ble-io") }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    val isBluetoothAvailable: Boolean get() = adapter != null
    val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    @Volatile
    private var gatt: BluetoothGatt? = null

    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var writeLatch: CountDownLatch? = null

    /** Negotiated MTU (0 until known). Upload packet size is capped at 509 like the official app. */
    @Volatile
    var negotiatedMtu: Int = 0
        private set

    val blePacketSize: Int
        get() = if (negotiatedMtu > 0) minOf(Protocol.BLE_PACKET_SIZE, negotiatedMtu - 3).coerceAtLeast(20)
        else Protocol.BLE_PACKET_SIZE

    @Volatile
    var connectedDevice: BluetoothDevice? = null
        private set

    @Volatile
    var deviceInfo: Protocol.DeviceInfo? = null
        private set

    val discoveredScreenSize: Protocol.ScreenSize?
        get() = deviceInfo?.screenSize

    /** Notifications from fa03, consumed by whoever is waiting for an ack. */
    private val notifications = LinkedBlockingQueue<ByteArray>()

    private val foundDevices = linkedMapOf<String, BluetoothDevice>()

    /** Runs [task] on the BLE IO thread. */
    fun io(task: () -> Unit) {
        ioExecutor.execute {
            try {
                task()
            } catch (e: Exception) {
                postStatus("Error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun shutdown() {
        ioExecutor.shutdownNow()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    // --- scanning ---

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = try {
                device.name ?: result.scanRecord?.deviceName
            } catch (_: SecurityException) {
                result.scanRecord?.deviceName
            } ?: return
            if (!name.startsWith("IDM-")) return
            val snapshot: List<BluetoothDevice>
            synchronized(foundDevices) {
                foundDevices[device.address] = device
                snapshot = foundDevices.values.toList()
            }
            mainHandler.post { listener?.onDevicesFound(snapshot) }
        }

        override fun onScanFailed(errorCode: Int) {
            postStatus("Scan failed (code $errorCode)")
        }
    }

    fun startScan(): Boolean {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            postStatus("Bluetooth LE scanning is not available on this device")
            return false
        }
        return try {
            scanner.startScan(scanCallback)
            postStatus("Scanning for iDotMatrix displays…")
            true
        } catch (e: Exception) {
            postStatus("Scan could not start: ${e.message}")
            false
        }
    }

    fun stopScan() {
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    // --- GATT ---

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    postStatus("Connected, discovering services…")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    writeLatch?.countDown()
                    writeLatch = null
                    gatt = null
                    writeCharacteristic = null
                    notifyCharacteristic = null
                    connectedDevice = null
                    mainHandler.post { listener?.onDisconnected("Disconnected (status $status)") }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                postStatus("Service discovery failed (status $status)")
                return
            }
            val service = g.getService(SERVICE_UUID)
            val writeChar = service?.getCharacteristic(WRITE_UUID)
            val notifyChar = service?.getCharacteristic(NOTIFY_UUID)
            if (writeChar == null || notifyChar == null) {
                postStatus("iDotMatrix service/characteristics not found on this device")
                return
            }
            writeCharacteristic = writeChar
            notifyCharacteristic = notifyChar
            g.setCharacteristicNotification(notifyChar, true)
            val cccd = notifyChar.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            try {
                g.requestMtu(512)
            } catch (_: Exception) {
            }
            connectedDevice = g.device
            mainHandler.post { listener?.onConnected(g.device) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = mtu
            postStatus("MTU $mtu, sending packets of up to $blePacketSize bytes")
        }

        @Deprecated("Deprecated in API 33, kept for older Android versions")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            characteristic.value?.copyOf()?.let { notifications.offer(it) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            notifications.offer(value.copyOf())
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            writeLatch?.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                postStatus("Enabling notifications failed (status $status)")
            }
        }
    }

    fun connect(device: BluetoothDevice) {
        stopScan()
        if (adapter == null) {
            postStatus("Bluetooth is not available on this device")
            return
        }
        notifications.clear()
        deviceInfo = null
        negotiatedMtu = 0
        postStatus("Connecting to ${deviceNameOf(device)}…")
        try {
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(context, false, gattCallback)
            }
        } catch (e: Exception) {
            postStatus("Connect failed: ${e.message}")
        }
    }

    fun disconnect() {
        try {
            stopScan()
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        connectedDevice = null
        writeLatch?.countDown()
        writeLatch = null
    }

    fun deviceNameOf(device: BluetoothDevice?): String {
        if (device == null) return "(none)"
        val name = try {
            device.name
        } catch (_: Exception) {
            null
        }
        return name ?: device.address
    }

    val isConnected: Boolean get() = gatt != null && writeCharacteristic != null

    // --- blocking send primitives (background thread only) ---

    /**
     * Writes one packet with response (like the official app) and waits for the write to
     * complete. With-response writes are fragmented by the stack at the MTU, so 509-byte
     * packets are fine.
     */
    private fun writePacket(packet: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = writeCharacteristic ?: return false
        return try {
            @Suppress("DEPRECATION")
            ch.value = packet
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val latch = CountDownLatch(1)
            writeLatch = latch
            @Suppress("DEPRECATION")
            val started = g.writeCharacteristic(ch)
            if (!started) {
                writeLatch = null
                return false
            }
            val finished = latch.await(5, TimeUnit.SECONDS)
            writeLatch = null
            finished
        } catch (e: Exception) {
            postStatus("Write failed: ${e.message}")
            writeLatch = null
            false
        }
    }

    /** Waits for the first notification matching [matches]; non-matching ones are skipped. */
    private fun awaitNotification(timeoutMs: Long, matches: (ByteArray) -> Boolean): ByteArray? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0) return null
            val data = notifications.poll(remainingMs, TimeUnit.MILLISECONDS) ?: return null
            if (matches(data)) return data
        }
    }

    /**
     * Sends a command. For commands the device acknowledges, waits for the `05 00 <cmd> <sub>
     * <status>` answer: returns true when accepted, false when rejected or no answer arrived
     * within [timeoutMs] (the Python library only logs a missing acknowledgement).
     */
    fun sendCommand(
        data: ByteArray,
        waitForAck: Boolean = Protocol.isAcknowledgedCommand(data),
        timeoutMs: Long = 3000,
    ): Boolean {
        check(isConnected) { "Not connected" }
        if (!writePacket(data)) {
            postStatus("Command could not be sent")
            return false
        }
        if (!waitForAck) return true
        val opcode = data[2].toInt() and 0xFF
        val subcommand = data[3].toInt() and 0xFF
        val ack = awaitNotification(timeoutMs) { n ->
            n.size >= 5 && (n[0].toInt() and 0xFF) == 5 && (n[1].toInt() and 0xFF) == 0 &&
                (n[2].toInt() and 0xFF) == opcode && (n[3].toInt() and 0xFF) == subcommand
        }
        return when {
            ack == null -> {
                postStatus("No acknowledgement from the display (command was sent)")
                false
            }
            (ack[4].toInt() and 0xFF) == 1 -> true
            else -> {
                postStatus("Display rejected the command (status ${ack[4].toInt() and 0xFF})")
                false
            }
        }
    }

    /** Writes raw bytes with response and waits for the write to finish (background thread). */
    fun writeOnceBlocking(packet: ByteArray): Boolean = writePacket(packet)

    /**
     * Sends a byte stream larger than one packet (e.g. a text packet) by splitting it into
     * MTU-sized writes. The device reassembles the byte stream; the ATT MTU is not part of
     * the protocol (see `docs/DEVICE-PROTOCOL.md`).
     */
    fun sendBytesBlocking(data: ByteArray): Boolean {
        for (chunk in Protocol.splitIntoChunks(data, blePacketSize)) {
            if (!writePacket(chunk)) return false
            Thread.sleep(20)
        }
        return true
    }

    /**
     * Asks the device about itself by sending the set-time command (the only way it reveals
     * its firmware/screen type) and parsing the reply. Also sets the device clock.
     */
    fun requestDeviceInfo(timeoutMs: Long = 5000): Protocol.DeviceInfo? {
        check(isConnected) { "Not connected" }
        val command = Protocol.setTimeCommand()
        if (!writePacket(command)) return null
        val reply = awaitNotification(timeoutMs) { Protocol.parseDeviceInfo(it) != null } ?: return null
        val info = Protocol.parseDeviceInfo(reply)
        deviceInfo = info
        return info
    }

    /**
     * Sends an upload built by [Protocol.createStaticImagePackets]: every 4096-byte chunk is
     * written packet by packet (20 ms apart, like the official app) and the next chunk waits
     * for the device's acknowledgement. A "finished" answer to an early chunk means the device
     * already has this exact data and the rest is skipped.
     *
     * @return true when the device confirmed the upload is complete.
     */
    fun sendUploadPackets(
        chunks: List<List<ByteArray>>,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Boolean {
        check(isConnected) { "Not connected" }
        chunks.forEachIndexed { index, packets ->
            for (packet in packets) {
                if (!writePacket(packet)) {
                    postStatus("Upload failed while writing (chunk ${index + 1}/${chunks.size})")
                    return false
                }
                Thread.sleep(20) // pacing of the official app between BLE packets
            }
            val ackBytes = awaitNotification(5000) { Protocol.parseUploadNotification(it) != null }
            when (Protocol.parseUploadNotification(ackBytes ?: ByteArray(0))) {
                Protocol.UploadStatus.NEXT -> onProgress?.invoke(index + 1, chunks.size)
                Protocol.UploadStatus.FINISHED -> {
                    onProgress?.invoke(chunks.size, chunks.size)
                    return true
                }
                Protocol.UploadStatus.ERROR -> {
                    postStatus("Display rejected the upload at chunk ${index + 1}/${chunks.size} (not enough space?)")
                    return false
                }
                null -> {
                    postStatus("Display did not acknowledge chunk ${index + 1}/${chunks.size} within 5 s")
                    return false
                }
            }
        }
        onProgress?.invoke(chunks.size, chunks.size)
        return true
    }

    private fun postStatus(message: String) {
        mainHandler.post { listener?.onStatus(message) }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("000000fa-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID: UUID = UUID.fromString("0000fa02-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("0000fa03-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val DEVICE_NAME_PREFIX = "IDM-"
    }
}

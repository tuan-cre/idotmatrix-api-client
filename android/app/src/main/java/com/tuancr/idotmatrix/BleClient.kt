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
import android.bluetooth.le.ScanSettings
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
class BleClient(private val context: Context) : DisplayClient {

    override val isDemo: Boolean get() = false

    @Volatile
    override var listener: DisplayClient.Listener? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Single thread for all blocking GATT work, so writes/ack waits never interleave. */
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ble-io") }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    override val isBluetoothAvailable: Boolean get() = adapter != null
    override val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    @Volatile
    private var gatt: BluetoothGatt? = null

    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var writeLatch: CountDownLatch? = null

    // Connection attempt state: a plain connectGatt() call can hang forever or fail
    // transiently with GATT status 133, so attempts are closed, timed out, and
    // retried once instead of silently doing nothing (the "tap Connect, nothing
    // happens" failure mode).
    @Volatile
    private var servicesReady = false

    @Volatile
    private var userDisconnecting = false

    private var pendingDevice: BluetoothDevice? = null
    private var connectAttempts = 0
    private var discoverRetries = 0

    private val connectTimeoutRunnable = Runnable {
        if (!servicesReady && gatt != null && pendingDevice != null) {
            val name = bluetoothDeviceName(pendingDevice)
            closeGatt()
            pendingDevice = null
            postStatus(
                "Connecting to $name timed out after 15 s — keep the panel close and powered, " +
                    "then tap Connect again. (If this repeats, send me this exact message.)"
            )
            mainHandler.post { listener?.onDisconnected("Connection timed out") }
        }
    }

    private val reconnectRunnable = Runnable {
        pendingDevice?.let { connectAttempt(it) }
    }

    /** Negotiated MTU (0 until known). Upload packet size is capped at 509 like the official app. */
    @Volatile
    var negotiatedMtu: Int = 0
        private set

    override val blePacketSize: Int
        get() = if (negotiatedMtu > 0) minOf(Protocol.BLE_PACKET_SIZE, negotiatedMtu - 3).coerceAtLeast(20)
        else Protocol.BLE_PACKET_SIZE

    @Volatile
    var connectedDevice: BluetoothDevice? = null
        private set

    @Volatile
    override var deviceInfo: Protocol.DeviceInfo? = null
        private set

    override val discoveredScreenSize: Protocol.ScreenSize?
        get() = deviceInfo?.screenSize

    /** Notifications from fa03, consumed by whoever is waiting for an ack. */
    private val notifications = LinkedBlockingQueue<ByteArray>()

    private val foundDevices = linkedMapOf<String, DisplayDevice>()

    /** Runs [task] on the BLE IO thread. */
    override fun io(task: () -> Unit) {
        ioExecutor.execute {
            try {
                task()
            } catch (e: Exception) {
                postStatus("Error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    override fun shutdown() {
        userDisconnecting = true
        pendingDevice = null
        closeGatt()
        ioExecutor.shutdownNow()
    }

    // --- scanning ---

    @Volatile
    private var isScanning = false

    private var scanRetryScheduled = false

    private val scanTimeoutRunnable = Runnable {
        if (isScanning) {
            stopScan()
            val foundAny = synchronized(foundDevices) { foundDevices.isNotEmpty() }
            postStatus(
                if (foundAny) "Scan finished — pick a display above and tap Connect."
                else "No display found in 30 s. Check: panel powered on and nearby, Nearby devices permission " +
                    "allowed (Settings > Apps > iDotMatrix Studio > Permissions), Bluetooth on. " +
                    "On Android 11 and older the system Location toggle must also be on."
            )
        }
    }

    private val scanStartRunnable = Runnable { beginScan() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val record = result.scanRecord
            val name = try {
                device.name ?: record?.deviceName
            } catch (_: SecurityException) {
                record?.deviceName
            }
            val advertisesService = record?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            // Panels advertise as IDM-xxxxxx, but the name can be missing from a scan
            // result when the name permission has not been granted yet — also accept
            // anything advertising the iDotMatrix service.
            val nameMatches = name?.startsWith(DEVICE_NAME_PREFIX) == true
            if (!nameMatches && !advertisesService) return
            val snapshot: List<DisplayDevice>
            synchronized(foundDevices) {
                if (foundDevices.containsKey(device.address)) return
                foundDevices[device.address] = DisplayDevice(device.address, name, device)
                snapshot = foundDevices.values.toList()
            }
            mainHandler.post { listener?.onDevicesFound(snapshot) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            when (errorCode) {
                SCAN_FAILED_ALREADY_STARTED -> {
                    // A previous scan is still registered with the stack (stop is
                    // asynchronous). Wait briefly and retry once instead of failing.
                    if (!scanRetryScheduled) {
                        scanRetryScheduled = true
                        postStatus("Scan was already running — restarting it…")
                        mainHandler.postDelayed(scanStartRunnable, 600)
                    } else {
                        scanRetryScheduled = false
                        postStatus("Scan could not restart (code 1). Turn Bluetooth off and on, then tap Scan.")
                    }
                }
                SCAN_FAILED_REGISTRATION_FAILED -> postStatus(
                    "Scan registration failed (code 2). Turn Bluetooth off and on, then tap Scan again."
                )
                SCAN_FAILED_INTERNAL_ERROR -> postStatus(
                    "Scan failed internally (code 3). Turn Bluetooth off and on, then tap Scan again."
                )
                SCAN_FAILED_FEATURE_UNSUPPORTED -> postStatus(
                    "BLE scanning is not supported in this mode on this phone (code 4)."
                )
                else -> postStatus("Scan failed (code $errorCode). Turn Bluetooth off and on, then tap Scan again.")
            }
        }
    }

    private fun hasScanPermission(): Boolean {
        val permission = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> Manifest.permission.BLUETOOTH_SCAN
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> Manifest.permission.ACCESS_FINE_LOCATION
            else -> return true
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun beginScan(): Boolean {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            postStatus("Bluetooth LE scanning is not available on this device")
            return false
        }
        return try {
            // Low-latency mode: panels may advertise infrequently, and the user is
            // actively waiting for this scan (it auto-stops after 30 s anyway).
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build()
            scanner.startScan(null, settings, scanCallback)
            isScanning = true
            scanRetryScheduled = false
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
            postStatus("Scanning for iDotMatrix displays…")
            true
        } catch (e: SecurityException) {
            isScanning = false
            postStatus("Bluetooth permission missing — allow it, then tap Scan again. (${e.message})")
            false
        } catch (e: Exception) {
            isScanning = false
            postStatus("Scan could not start: ${e.message}")
            false
        }
    }

    override fun startScan(): Boolean {
        if (!hasScanPermission()) {
            postStatus("Bluetooth scan permission is missing — allow it in the dialog, then tap Scan again.")
            return false
        }
        if (adapter?.isEnabled != true) {
            postStatus("Bluetooth is off — turn it on, then tap Scan.")
            return false
        }
        // Never collide with a still-running scan (that is error code 1): stop first,
        // then start on the next main-loop turn so the stack can unregister.
        stopScan()
        mainHandler.removeCallbacks(scanStartRunnable)
        mainHandler.post(scanStartRunnable)
        postStatus("Scanning for iDotMatrix displays…")
        return true
    }

    override fun stopScan() {
        mainHandler.removeCallbacks(scanStartRunnable)
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (isScanning) {
            try {
                adapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Exception) {
            }
            isScanning = false
        }
    }

    // --- GATT ---

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return // stale callback from a client we already closed
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    postStatus("Connected, discovering services…")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasReady = servicesReady
                    writeLatch?.countDown()
                    writeLatch = null
                    gatt = null
                    writeCharacteristic = null
                    notifyCharacteristic = null
                    connectedDevice = null
                    servicesReady = false
                    if (!wasReady && !userDisconnecting && pendingDevice != null && connectAttempts < 2) {
                        postStatus("Connection failed (GATT status $status) — retrying once…")
                        mainHandler.postDelayed(reconnectRunnable, 800)
                    } else {
                        if (!wasReady && !userDisconnecting) {
                            postStatus(
                                "Connection failed (GATT status $status) after retrying. " +
                                    "Move the panel closer, turn it off/on, then tap Connect again."
                            )
                        }
                        mainHandler.post {
                            listener?.onDisconnected(
                                if (userDisconnecting) "Disconnected." else "Disconnected (status $status)"
                            )
                        }
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return // stale callback from a closed client
            val service = if (status == BluetoothGatt.GATT_SUCCESS) g.getService(SERVICE_UUID) else null
            val writeChar = service?.getCharacteristic(WRITE_UUID)
            val notifyChar = service?.getCharacteristic(NOTIFY_UUID)
            if (writeChar == null || notifyChar == null) {
                if (discoverRetries < 2) {
                    discoverRetries++
                    postStatus("Service discovery incomplete (status $status) — retrying…")
                    mainHandler.postDelayed({ g.discoverServices() }, 600)
                    return
                }
                val seen = try {
                    g.services.joinToString(", ") { it.uuid.toString() }
                } catch (_: Exception) {
                    ""
                }
                postStatus("iDotMatrix service not found on this device (status $status). Services seen: $seen")
                closeGatt()
                pendingDevice = null
                mainHandler.post { listener?.onDisconnected("iDotMatrix service not found") }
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
            servicesReady = true
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            val raw = g.device
            val display = DisplayDevice(raw.address, bluetoothDeviceName(raw), raw)
            mainHandler.post { listener?.onConnected(display) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = mtu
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

    /** Closes the current GATT client (if any) and clears connection state. Idempotent. */
    private fun closeGatt() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        val client = gatt
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        connectedDevice = null
        servicesReady = false
        writeLatch?.countDown()
        writeLatch = null
        if (client != null) {
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun scheduleReconnectOnce() {
        if (connectAttempts < 2 && pendingDevice != null && !userDisconnecting) {
            postStatus("Retrying connection once…")
            mainHandler.postDelayed(reconnectRunnable, 800)
        }
    }

    private fun connectAttempt(device: BluetoothDevice) {
        // A leaked previous client is the classic cause of GATT status 133 and
        // connections that silently never complete — always close it first.
        closeGatt()
        notifications.clear()
        deviceInfo = null
        negotiatedMtu = 0
        discoverRetries = 0
        connectAttempts++
        postStatus("Connecting to ${bluetoothDeviceName(device)}…")
        try {
            // Plain (auto) transport: TRANSPORT_LE makes some stacks fail the
            // connection with status 133, and the panel is BLE-only anyway.
            gatt = device.connectGatt(context, false, gattCallback)
            if (gatt == null) {
                postStatus("connectGatt returned no client")
                scheduleReconnectOnce()
                return
            }
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            postStatus("Connect failed: ${e.message}")
            scheduleReconnectOnce()
        }
    }

    override fun connect(device: DisplayDevice) {
        stopScan()
        if (adapter == null) {
            postStatus("Bluetooth is not available on this device")
            return
        }
        val raw = device.bluetoothDevice ?: try {
            adapter.getRemoteDevice(device.address)
        } catch (_: Exception) {
            null
        }
        if (raw == null) {
            postStatus("The remembered display is no longer reachable — scan again.")
            mainHandler.post { listener?.onDisconnected("Display not reachable") }
            return
        }
        userDisconnecting = false
        connectAttempts = 0
        pendingDevice = raw
        connectAttempt(raw)
    }

    override fun disconnect() {
        userDisconnecting = true
        pendingDevice = null
        stopScan()
        closeGatt()
    }

    override fun deviceNameOf(device: DisplayDevice?): String {
        if (device == null) return "(none)"
        val raw = device.bluetoothDevice
        if (raw != null) return bluetoothDeviceName(raw)
        return device.name ?: device.address
    }

    private fun bluetoothDeviceName(device: BluetoothDevice?): String {
        if (device == null) return "(none)"
        val name = try {
            device.name
        } catch (_: Exception) {
            null
        }
        return name ?: device.address
    }

    override val isConnected: Boolean get() = gatt != null && writeCharacteristic != null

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
    override fun sendCommand(
        data: ByteArray,
        waitForAck: Boolean,
        timeoutMs: Long,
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
    override fun sendBytesBlocking(data: ByteArray): Boolean {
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
    override fun requestDeviceInfo(timeoutMs: Long): Protocol.DeviceInfo? {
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
    /** Set from any thread (the Cancel button) to stop [sendUploadPackets] between packets. */
    @Volatile
    override var uploadCancelled: Boolean = false
        private set

    override fun cancelUpload() {
        uploadCancelled = true
    }

    override fun sendUploadPackets(
        chunks: List<List<ByteArray>>,
        onProgress: ((done: Int, total: Int) -> Unit)?,
    ): Boolean {
        check(isConnected) { "Not connected" }
        uploadCancelled = false
        chunks.forEachIndexed { index, packets ->
            for (packet in packets) {
                if (uploadCancelled) {
                    postStatus("Upload cancelled.")
                    return false
                }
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

        private const val SCAN_TIMEOUT_MS = 30000L
        private const val CONNECT_TIMEOUT_MS = 15000L
        // BluetoothLeScanner.ScanCallback failure codes (android.bluetooth.le.ScanCallback)
        private const val SCAN_FAILED_ALREADY_STARTED = 1
        private const val SCAN_FAILED_REGISTRATION_FAILED = 2
        private const val SCAN_FAILED_INTERNAL_ERROR = 3
        private const val SCAN_FAILED_FEATURE_UNSUPPORTED = 4
    }
}

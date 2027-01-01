package com.tuancr.idotmatrix

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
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
 *
 * The activity asks for the Bluetooth permission before it scans or connects, and Android ends
 * the process when the user takes the permission away, so the calls here do not check it again.
 */
@SuppressLint("MissingPermission")
class BleClient(context: Context) : DisplayClient {

    // the client can outlive a screen for a moment: never hold on to the activity
    private val context: Context = context.applicationContext

    override val isDemo: Boolean get() = false

    @Volatile
    override var listener: DisplayClient.Listener? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Single thread for all blocking GATT work, so writes/ack waits never interleave. */
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ble-io") }

    private val bluetoothManager =
        this.context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    override val isBluetoothAvailable: Boolean get() = adapter != null
    override val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var writeCharacteristic: BluetoothGattCharacteristic? = null

    /** A write waiting for its callback; [ok] is only true when the stack confirmed it. */
    private class PendingWrite {
        val latch = CountDownLatch(1)

        @Volatile
        var ok = false

        fun finish(success: Boolean) {
            ok = success
            latch.countDown()
        }
    }

    @Volatile
    private var pendingWrite: PendingWrite? = null

    /** A GATT read waiting for its callback (heartbeat). */
    private class PendingRead {
        val latch = CountDownLatch(1)

        @Volatile
        var ok = false

        fun finish(success: Boolean) {
            ok = success
            latch.countDown()
        }
    }

    @Volatile
    private var pendingRead: PendingRead? = null

    // Dead-link detection: after this much silence read the standard GATT device-name
    // characteristic (see docs/DEVICE-PROTOCOL.md — Heartbeat). 0 disables it.
    @Volatile
    private var heartbeatIntervalMs = 0L

    /** Uptime of the last confirmed write or notification from the display. */
    @Volatile
    private var lastActivityMs = 0L

    private val heartbeatRunnable = Runnable { heartbeatCheck() }

    @Volatile
    private var highPriority = false

    // Connection attempt state, only touched on the main thread: a plain connectGatt() call
    // can hang forever or fail transiently with GATT status 133, so attempts are closed,
    // timed out, and retried once instead of silently doing nothing.
    @Volatile
    private var servicesReady = false
    private var notificationsRequested = false
    private var pendingDevice: BluetoothDevice? = null
    private var connectAttempts = 0
    private var discoverRetries = 0

    @Volatile
    private var isShutDown = false

    private val connectTimeoutRunnable = Runnable {
        if (!servicesReady && pendingDevice != null) {
            val name = bluetoothDeviceName(pendingDevice)
            connectionFailed("Connecting to $name timed out. Keep the display close and powered, then try again.")
        }
    }

    private val mtuTimeoutRunnable = Runnable { gatt?.let { enableNotifications(it) } }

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
    override fun io(task: () -> Unit): Boolean {
        if (isShutDown) return false
        return try {
            ioExecutor.execute {
                try {
                    task()
                } catch (e: Exception) {
                    if (!isShutDown) postStatus("Error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    override fun shutdown() {
        isShutDown = true
        pendingDevice = null
        stopScan()
        closeGatt()
        ioExecutor.shutdownNow()
    }

    // --- heartbeat & connection priority ---

    /**
     * Enables dead-link detection: after [intervalMs] without a write or notification, the
     * GATT device-name characteristic is read. Any answer counts as alive; a failed or
     * unanswered read closes the link so the activity's reconnect logic can restore it.
     * This is the same read the Python library uses — unlike the old brightness ping it does
     * not wake a screen that was switched off.
     */
    override fun setHeartbeatInterval(intervalMs: Long) {
        heartbeatIntervalMs = intervalMs.coerceAtLeast(0L)
        mainHandler.removeCallbacks(heartbeatRunnable)
        if (heartbeatIntervalMs > 0 && isConnected) {
            lastActivityMs = SystemClock.elapsedRealtime()
            scheduleHeartbeat(heartbeatIntervalMs)
        }
    }

    private fun scheduleHeartbeat(delayMs: Long) {
        mainHandler.removeCallbacks(heartbeatRunnable)
        if (delayMs > 0 && heartbeatIntervalMs > 0 && isConnected) {
            mainHandler.postDelayed(heartbeatRunnable, delayMs)
        }
    }

    /** Asks the stack for a faster connection interval while a live game renders. */
    override fun setHighPriority(high: Boolean) {
        highPriority = high
        requestPriority(gatt, high)
    }

    private fun requestPriority(g: BluetoothGatt?, high: Boolean) {
        if (g == null) return
        try {
            g.requestConnectionPriority(
                if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            )
        } catch (_: Exception) {
        }
    }

    private fun markActivity() {
        lastActivityMs = SystemClock.elapsedRealtime()
    }

    private fun heartbeatCheck() {
        if (isShutDown || heartbeatIntervalMs <= 0 || !isConnected) return
        val silentFor = SystemClock.elapsedRealtime() - lastActivityMs
        if (silentFor < heartbeatIntervalMs) {
            scheduleHeartbeat(heartbeatIntervalMs - silentFor)
            return
        }
        val queued = io {
            if (isShutDown || heartbeatIntervalMs <= 0 || !isConnected) return@io
            // An upload or command may have run while this task waited on the IO thread.
            val silentNow = SystemClock.elapsedRealtime() - lastActivityMs
            if (silentNow < heartbeatIntervalMs) {
                scheduleHeartbeat(heartbeatIntervalMs - silentNow)
                return@io
            }
            val client = gatt
            val alive = client != null && readDeviceName(client)
            if (alive) {
                markActivity()
                scheduleHeartbeat(heartbeatIntervalMs)
            } else if (client != null && client === gatt && isConnected && heartbeatIntervalMs > 0) {
                mainHandler.post {
                    if (client === gatt && isConnected) {
                        postStatus("Connection heartbeat failed — the display is not responding.")
                        onLinkLost(BluetoothGatt.GATT_FAILURE)
                    }
                }
            }
        }
        if (!queued) return
    }

    /** Reads the standard GATT device-name characteristic; any answer means the link is alive. */
    private fun readDeviceName(g: BluetoothGatt): Boolean {
        val nameChar = g.getService(GATT_SERVICE_UUID)?.getCharacteristic(DEVICE_NAME_UUID) ?: return false
        val read = PendingRead()
        pendingRead = read
        return try {
            if (!g.readCharacteristic(nameChar)) {
                false
            } else {
                read.latch.await(HEARTBEAT_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS) && read.ok
            }
        } catch (_: Exception) {
            false
        } finally {
            pendingRead = null
        }
    }

    /**
     * Measures acked write round trips on the connected display: a 1-pixel toggle and a
     * 3-colour-group dummy frame (the Pong frame budget of GAME-RENDERING.md), once with the
     * balanced connection priority and once with CONNECTION_PRIORITY_HIGH, then restores the
     * game's priority. Blocking — call from [io]. Draws three test pixels on the panel
     * (white/black at the top-left, cyan top-right, magenta bottom-right) and leaves them
     * there. Returns a short report for the diagnostics log.
     */
    override fun runWriteBenchmark(rounds: Int): String {
        val g = gatt
        if (!isConnected || g == null) return "Benchmark failed: not connected."
        val count = rounds.coerceIn(10, 200)
        val perCommand = Protocol.graffitiPixelsPerCommand(blePacketSize)
        val width = discoveredScreenSize?.width ?: 32
        val height = discoveredScreenSize?.height ?: 32
        val on = Protocol.graffitiCommands(255, 255, 255, listOf(0 to 0), perCommand).first()
        val off = Protocol.graffitiCommands(0, 0, 0, listOf(0 to 0), perCommand).first()
        val groups = listOf(
            Protocol.graffitiCommands(0, 0, 0, listOf(0 to 0), perCommand).first(),
            Protocol.graffitiCommands(0, 255, 255, listOf((width - 1).coerceAtLeast(0) to 0), perCommand).first(),
            Protocol.graffitiCommands(255, 0, 255, listOf((width - 1).coerceAtLeast(0) to (height - 1).coerceAtLeast(0)), perCommand).first(),
        )
        val frames = (count / 4).coerceAtLeast(5)

        fun measure(): String? {
            val pixelStart = System.nanoTime()
            var pixelWrites = 0
            for (i in 0 until count) {
                if (!writePacket(if (i % 2 == 0) on else off)) break
                pixelWrites++
            }
            val pixelMs = (System.nanoTime() - pixelStart) / 1_000_000
            if (pixelWrites == 0) return null
            val frameStart = System.nanoTime()
            var framesSent = 0
            frameLoop@ for (i in 0 until frames) {
                for (packet in groups) {
                    if (!writePacket(packet)) break@frameLoop
                }
                framesSent++
            }
            val frameMs = (System.nanoTime() - frameStart) / 1_000_000
            if (framesSent == 0) return null
            val writesPerSec = pixelWrites * 1000.0 / pixelMs.coerceAtLeast(1)
            val fps = framesSent * 1000.0 / frameMs.coerceAtLeast(1)
            return "%.0f/s (%.1f ms) · frame %.1f fps".format(
                Locale.US, writesPerSec, pixelMs.toDouble() / pixelWrites, fps,
            )
        }

        requestPriority(g, false)
        try {
            Thread.sleep(300)
        } catch (_: InterruptedException) {
            return "Benchmark cancelled."
        }
        val balanced = measure() ?: return "Benchmark failed while measuring balanced priority — display lost?"
        requestPriority(g, true)
        try {
            Thread.sleep(300)
        } catch (_: InterruptedException) {
            requestPriority(g, highPriority)
            return "Benchmark cancelled."
        }
        val high = measure() ?: run {
            requestPriority(g, highPriority)
            return "Benchmark failed while measuring high priority — display lost?"
        }
        requestPriority(g, highPriority)
        return "BLE benchmark ($count writes): balanced $balanced; high priority $high."
    }

    // --- scanning ---

    @Volatile
    private var isScanning = false

    private var scanRetryScheduled = false

    private val scanTimeoutRunnable = Runnable {
        if (isScanning) {
            stopScan()
            postLinkState(scanning = false, connecting = false)
            val foundAny = synchronized(foundDevices) { foundDevices.isNotEmpty() }
            postStatus(
                if (foundAny) "Scan finished — tap your display to connect."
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
                        return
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
            postLinkState(scanning = false, connecting = false)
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
            postLinkState(scanning = false, connecting = false)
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
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
            postStatus("Scanning for iDotMatrix displays…")
            true
        } catch (e: SecurityException) {
            isScanning = false
            postLinkState(scanning = false, connecting = false)
            postStatus("Bluetooth permission missing — allow it, then tap Scan again. (${e.message})")
            false
        } catch (e: Exception) {
            isScanning = false
            postLinkState(scanning = false, connecting = false)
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
        synchronized(foundDevices) { foundDevices.clear() } // a new scan only lists what is there now
        scanRetryScheduled = false
        mainHandler.post(scanStartRunnable)
        postLinkState(scanning = true, connecting = false)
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

    // GATT callbacks arrive on a binder thread. Everything that changes the connection state is
    // handed to the main thread, where connect/disconnect/timeouts run too, so none of it races.
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED && g === gatt) pendingWrite?.finish(false)
            mainHandler.post {
                if (g !== gatt) return@post // stale callback from a client we already closed
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        postStatus("Connected, discovering services…")
                        g.discoverServices()
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> onLinkLost(status)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            mainHandler.post { if (g === gatt) onServices(g, status) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            mainHandler.post { if (g === gatt) enableNotifications(g) }
        }

        @Deprecated("Deprecated in API 33, kept for older Android versions")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            markActivity()
            @Suppress("DEPRECATION")
            characteristic.value?.copyOf()?.let { notifications.offer(it) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            markActivity()
            notifications.offer(value.copyOf())
        }

        @Deprecated("Deprecated in API 33, kept for older Android versions")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            markActivity()
            if (g === gatt) pendingRead?.finish(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            markActivity()
            if (g === gatt) pendingRead?.finish(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g === gatt) pendingWrite?.finish(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                postStatus("Enabling notifications failed (status $status)")
            }
            mainHandler.post { if (g === gatt) finishSetup(g) }
        }
    }

    // Android runs one GATT operation at a time and silently refuses a second one. The setup is
    // therefore a chain: services -> MTU -> notifications -> ready. Announcing the connection
    // earlier makes the first command (the device info request) fail.

    private fun onServices(g: BluetoothGatt, status: Int) {
        val service = if (status == BluetoothGatt.GATT_SUCCESS) g.getService(SERVICE_UUID) else null
        val writeChar = service?.getCharacteristic(WRITE_UUID)
        if (writeChar == null || service.getCharacteristic(NOTIFY_UUID) == null) {
            if (discoverRetries < 2) {
                discoverRetries++
                postStatus("Service discovery incomplete (status $status) — retrying…")
                mainHandler.postDelayed({ if (g === gatt) g.discoverServices() }, 600)
            } else {
                connectAttempts = MAX_CONNECT_ATTEMPTS // another try finds the same services
                connectionFailed("This device does not offer the iDotMatrix service (status $status).")
            }
            return
        }
        writeCharacteristic = writeChar
        val requested = try {
            g.requestMtu(512)
        } catch (_: Exception) {
            false
        }
        if (requested) mainHandler.postDelayed(mtuTimeoutRunnable, MTU_TIMEOUT_MS) else enableNotifications(g)
    }

    private fun enableNotifications(g: BluetoothGatt) {
        mainHandler.removeCallbacks(mtuTimeoutRunnable)
        if (notificationsRequested) return // the device may change the MTU again later
        notificationsRequested = true
        val started = try {
            val notifyChar = g.getService(SERVICE_UUID)?.getCharacteristic(NOTIFY_UUID)
            val cccd = notifyChar?.getDescriptor(CCCD_UUID)
            if (notifyChar != null) g.setCharacteristicNotification(notifyChar, true)
            cccd != null && writeCccd(g, cccd)
        } catch (_: Exception) {
            false
        }
        if (!started) finishSetup(g)
    }

    private fun writeCccd(g: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        }
        @Suppress("DEPRECATION")
        cccd.value = value
        @Suppress("DEPRECATION")
        return g.writeDescriptor(cccd)
    }

    private fun finishSetup(g: BluetoothGatt) {
        if (servicesReady) return
        servicesReady = true
        connectAttempts = 0
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        val raw = g.device
        connectedDevice = raw
        markActivity()
        scheduleHeartbeat(heartbeatIntervalMs)
        if (highPriority) requestPriority(g, true)
        postLinkState(scanning = false, connecting = false)
        val display = DisplayDevice(raw.address, bluetoothDeviceName(raw), raw)
        mainHandler.post { if (g === gatt) listener?.onConnected(display) }
    }

    private fun onLinkLost(status: Int) {
        if (!servicesReady) {
            connectionFailed("Connection failed (GATT status $status). Move the display closer or restart it, then try again.")
            return
        }
        closeGatt()
        pendingDevice = null
        postLinkState(scanning = false, connecting = false)
        mainHandler.post { listener?.onDisconnected("Connection to the display was lost.", wasConnected = true) }
    }

    /** One failed attempt: tries once more, then reports [message]. */
    private fun connectionFailed(message: String) {
        closeGatt()
        if (pendingDevice != null && connectAttempts < MAX_CONNECT_ATTEMPTS && !isShutDown) {
            postStatus("Connecting did not work, trying once more…")
            mainHandler.postDelayed(reconnectRunnable, 800)
            return
        }
        pendingDevice = null
        postLinkState(scanning = false, connecting = false)
        mainHandler.post { listener?.onDisconnected(message, wasConnected = false) }
    }

    /** Closes the current GATT client (if any) and clears connection state. Idempotent. */
    private fun closeGatt() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(mtuTimeoutRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(heartbeatRunnable)
        val client = gatt
        gatt = null
        writeCharacteristic = null
        connectedDevice = null
        servicesReady = false
        notificationsRequested = false
        pendingWrite?.finish(false)
        pendingRead?.finish(false)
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
        } catch (e: Exception) {
            connectionFailed("Connecting failed: ${e.message}")
            return
        }
        if (gatt == null) {
            connectionFailed("Connecting failed: Bluetooth gave no connection. Turn Bluetooth off and on.")
            return
        }
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    override fun connect(device: DisplayDevice) {
        stopScan()
        val raw = device.bluetoothDevice ?: try {
            adapter?.getRemoteDevice(device.address)
        } catch (_: Exception) {
            null
        }
        if (raw == null) {
            postLinkState(scanning = false, connecting = false)
            mainHandler.post { listener?.onDisconnected("Display not reachable — scan again.", wasConnected = false) }
            return
        }
        postLinkState(scanning = false, connecting = true)
        connectAttempts = 0
        pendingDevice = raw
        connectAttempt(raw)
    }

    override fun disconnect() {
        pendingDevice = null
        stopScan()
        closeGatt()
        postLinkState(scanning = false, connecting = false)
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

    override val isConnected: Boolean get() = servicesReady && gatt != null

    // --- blocking send primitives (background thread only) ---

    /**
     * Writes one packet with response (like the official app) and waits for the write to
     * complete. Returns true only when the stack confirmed it.
     */
    private fun writePacket(packet: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = writeCharacteristic ?: return false
        val write = PendingWrite()
        pendingWrite = write
        return try {
            // "busy" only lasts until the previous operation reported back
            var started = startWrite(g, ch, packet)
            var tries = 0
            while (!started && tries++ < 10 && g === gatt) {
                Thread.sleep(20)
                started = startWrite(g, ch, packet)
            }
            val ok = started && write.latch.await(5, TimeUnit.SECONDS) && write.ok
            if (ok) markActivity()
            ok
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            postStatus("Write failed: ${e.message}")
            false
        } finally {
            pendingWrite = null
        }
    }

    private fun startWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, packet: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeCharacteristic(ch, packet, type) == BluetoothStatusCodes.SUCCESS
        }
        @Suppress("DEPRECATION")
        ch.value = packet
        ch.writeType = type
        @Suppress("DEPRECATION")
        return g.writeCharacteristic(ch)
    }

    /** Waits for the first notification matching [matches]; non-matching ones are skipped. */
    private fun awaitNotification(timeoutMs: Long, matches: (ByteArray) -> Boolean): ByteArray? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (isConnected) { // in slices, so a lost connection does not cost the whole timeout
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0) return null
            val data = notifications.poll(minOf(remainingMs, 200L), TimeUnit.MILLISECONDS) ?: continue
            if (matches(data)) return data
        }
        return null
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
        notifications.clear() // a late answer to an earlier command is not the answer to this one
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
        notifications.clear()
        val command = Protocol.setTimeCommand()
        if (!writePacket(command)) return null
        val reply = awaitNotification(timeoutMs) { Protocol.parseDeviceInfo(it) != null } ?: return null
        val info = Protocol.parseDeviceInfo(reply)
        deviceInfo = info
        return info
    }

    @Volatile
    override var uploadCancelled: Boolean = false
        private set

    override fun prepareUpload() {
        uploadCancelled = false
    }

    override fun cancelUpload() {
        uploadCancelled = true
    }

    /**
     * Sends an upload built by [Protocol.createStaticImagePackets]: every 4096-byte chunk is
     * written packet by packet (20 ms apart, like the official app) and the next chunk waits
     * for the device's acknowledgement. A "finished" answer to an early chunk means the device
     * already has this exact data and the rest is skipped.
     *
     * When a chunk is not acknowledged soon after its last write (the device drops a chunk
     * whose packets arrived more than about a second apart, see docs/DEVICE-PROTOCOL.md) the
     * whole chunk is sent again up to [UPLOAD_CHUNK_ATTEMPTS] times before giving up.
     *
     * Cancelling only takes effect between chunks. The device reads a chunk by the length in its
     * header: cut short, it waits for the rest and swallows the start of the next upload.
     *
     * @return true when the device confirmed the upload is complete.
     */
    override fun sendUploadPackets(
        chunks: List<List<ByteArray>>,
        onProgress: ((done: Int, total: Int) -> Unit)?,
    ): Boolean {
        check(isConnected) { "Not connected" }
        chunks.forEachIndexed { index, packets ->
            var acknowledged = false
            var attempts = 0
            while (!acknowledged) {
                if (uploadCancelled) return false
                attempts++
                notifications.clear()
                for (packet in packets) {
                    if (!writePacket(packet)) {
                        postStatus("Upload stopped while writing (chunk ${index + 1}/${chunks.size})")
                        return false
                    }
                    Thread.sleep(20) // pacing of the official app between BLE packets
                }
                val ackBytes = awaitNotification(UPLOAD_CHUNK_ACK_TIMEOUT_MS) {
                    Protocol.parseUploadNotification(it) != null
                }
                when (Protocol.parseUploadNotification(ackBytes ?: ByteArray(0))) {
                    Protocol.UploadStatus.NEXT -> {
                        onProgress?.invoke(index + 1, chunks.size)
                        acknowledged = true
                    }
                    Protocol.UploadStatus.FINISHED -> {
                        onProgress?.invoke(chunks.size, chunks.size)
                        return true
                    }
                    Protocol.UploadStatus.ERROR -> {
                        postStatus("The display refused chunk ${index + 1}/${chunks.size} (not enough space?)")
                        return false
                    }
                    null -> {
                        if (attempts < UPLOAD_CHUNK_ATTEMPTS) {
                            postStatus("No answer to chunk ${index + 1}/${chunks.size} — sending it again.")
                        } else {
                            postStatus(
                                "No answer to chunk ${index + 1}/${chunks.size} after $attempts tries " +
                                    "(${UPLOAD_CHUNK_ACK_TIMEOUT_MS / 1000} s each)."
                            )
                            return false
                        }
                    }
                }
            }
        }
        return true
    }

    private fun postLinkState(scanning: Boolean, connecting: Boolean) {
        mainHandler.post { listener?.onLinkState(scanning, connecting) }
    }

    private fun postStatus(message: String) {
        mainHandler.post { listener?.onStatus(message) }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("000000fa-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID: UUID = UUID.fromString("0000fa02-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("0000fa03-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Standard GAP service and Device Name characteristic used by the heartbeat read. */
        private val GATT_SERVICE_UUID: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
        private val DEVICE_NAME_UUID: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

        const val DEVICE_NAME_PREFIX = "IDM-"

        private const val SCAN_TIMEOUT_MS = 30000L
        private const val CONNECT_TIMEOUT_MS = 15000L
        private const val MTU_TIMEOUT_MS = 3000L
        private const val MAX_CONNECT_ATTEMPTS = 2
        private const val HEARTBEAT_READ_TIMEOUT_MS = 3000L
        private const val UPLOAD_CHUNK_ACK_TIMEOUT_MS = 1500L
        private const val UPLOAD_CHUNK_ATTEMPTS = 3
        // BluetoothLeScanner.ScanCallback failure codes (android.bluetooth.le.ScanCallback)
        private const val SCAN_FAILED_ALREADY_STARTED = 1
        private const val SCAN_FAILED_REGISTRATION_FAILED = 2
        private const val SCAN_FAILED_INTERNAL_ERROR = 3
        private const val SCAN_FAILED_FEATURE_UNSUPPORTED = 4
    }
}

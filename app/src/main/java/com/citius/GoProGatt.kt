package com.citius

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

internal data class GoProDevice(val name: String?, val address: String, val bonded: Boolean = false)

@SuppressLint("MissingPermission")
internal class GoProBleScanner(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val devices = LinkedHashMap<String, BluetoothDevice>()
    private var cancelScan: (() -> Unit)? = null

    private fun adapter() = app.getSystemService(BluetoothManager::class.java)?.adapter
        ?: throw IOException("Bluetooth is unavailable")

    fun stop() {
        cancelScan?.invoke()
        cancelScan = null
    }

    fun scan(
        durationMs: Long = 4000,
        onFinished: (List<GoProDevice>) -> Unit,
        onError: (Throwable) -> Unit
    ): () -> Unit {
        stop()
        val bt = adapter()
        check(bt.isEnabled) { "Turn on Bluetooth first" }
        devices.clear()
        bt.bondedDevices.orEmpty().forEach { device ->
            val name = device.name.orEmpty()
            val hasService = device.uuids?.any { it.uuid == GoProGatt.SERVICE } == true
            if (hasService || name.startsWith("GoPro", ignoreCase = true)) {
                devices[device.address] = device
            }
        }
        val scanner = bt.bluetoothLeScanner ?: throw IOException("Bluetooth LE scanner is unavailable")
        var done = false
        lateinit var callback: ScanCallback
        val finish = Runnable {
            if (done) return@Runnable
            done = true
            cancelScan = null
            runCatching { scanner.stopScan(callback) }
            onFinished(devices.values.map {
                GoProDevice(it.name, it.address, it.bondState == BluetoothDevice.BOND_BONDED)
            })
        }
        callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post { if (!done) devices[result.device.address] = result.device }
            }

            override fun onBatchScanResults(results: List<ScanResult>) {
                main.post { if (!done) results.forEach { devices[it.device.address] = it.device } }
            }

            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (done) return@post
                    done = true
                    cancelScan = null
                    main.removeCallbacks(finish)
                    if (devices.isNotEmpty()) {
                        onFinished(devices.values.map {
                            GoProDevice(it.name, it.address, it.bondState == BluetoothDevice.BOND_BONDED)
                        })
                    } else onError(IOException("Bluetooth scan failed ($errorCode)"))
                }
            }
        }
        val stopNow = {
            if (!done) {
                done = true
                main.removeCallbacks(finish)
                runCatching { scanner.stopScan(callback) }
            }
        }
        cancelScan = stopNow
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(GoProGatt.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        main.postDelayed(finish, durationMs)
        return stopNow
    }

    fun singleOrAddress(address: String): String {
        val trimmed = address.trim()
        if (trimmed.isNotEmpty()) return trimmed.uppercase()
        if (devices.isEmpty()) {
            adapter().bondedDevices.orEmpty().forEach { device ->
                if (device.uuids?.any { it.uuid == GoProGatt.SERVICE } == true ||
                    device.name.orEmpty().startsWith("GoPro", ignoreCase = true)) {
                    devices[device.address] = device
                }
            }
        }
        return devices.keys.singleOrNull()
            ?: error(if (devices.isEmpty()) "Scan for a GoPro camera or enter its Bluetooth address"
                else "Multiple GoPro cameras found; specify an address")
    }

    fun connectFactory(address: String): suspend () -> Hero7Control {
        val normalized = address.trim().uppercase()
        return {
            withContext(Dispatchers.Main.immediate) { stop() }
            val bt = adapter()
            check(bt.isEnabled) { "Bluetooth is turned off" }
            val device = devices[normalized] ?: bt.getRemoteDevice(normalized)
            val gatt = GoProGatt(app, device)
            gatt.open()
            Hero7BleProtocol(gatt::exchange, gatt::close)
        }
    }
}

/** One connection to a selected GoPro. All GATT calls and callbacks use the main looper. */
@SuppressLint("MissingPermission")
internal class GoProGatt(context: Context, val device: BluetoothDevice) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Mutex()
    private var gatt: BluetoothGatt? = null
    private var closed = false
    private var ready = false
    private var pendingStep: String? = null
    private var att: CompletableDeferred<Unit>? = null
    private var reply: CompletableDeferred<ByteArray>? = null
    private var replyCharacteristic: UUID? = null
    private var replyId: Byte = 0
    private var reader = GoProPacketReader()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                abortAttempt(IOException("GoPro Bluetooth disconnected (GATT $status)"))
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                complete("connect", status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g === gatt) complete("discover", status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g === gatt) complete("subscribe ${descriptor.characteristic.uuid}", status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (g === gatt) complete("write ${ch.uuid}", status)
        }

        @Deprecated("Android 9–12 callback")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (g === gatt) ch.value?.let { packet(ch.uuid, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (g === gatt) packet(ch.uuid, value)
        }
    }

    private fun packet(uuid: UUID, bytes: ByteArray) {
        val waiter = reply ?: return
        if (uuid != replyCharacteristic || waiter.isCompleted) return
        try {
            val message = reader.accept(bytes) ?: return
            // A subscription can publish status updates alongside the reply to a query.
            if (message.first() == replyId) waiter.complete(message)
        } catch (e: IllegalArgumentException) {
            waiter.completeExceptionally(IOException("Malformed GoPro BLE reply: ${e.message}", e))
        }
    }

    private fun complete(step: String, status: Int) {
        if (pendingStep != step) return
        if (status == BluetoothGatt.GATT_SUCCESS) att?.complete(Unit)
        else att?.completeExceptionally(IOException("GoPro Bluetooth $step failed (GATT $status)"))
    }

    private suspend fun step(label: String, timeoutMs: Long = 5000, start: () -> Boolean) {
        val wait = CompletableDeferred<Unit>()
        pendingStep = label
        att = wait
        try {
            if (!start()) throw IOException("Android could not start GoPro Bluetooth $label")
            withTimeoutOrNull(timeoutMs) { wait.await() } ?: throw IOException("GoPro Bluetooth $label timed out")
        } finally {
            pendingStep = null
            att = null
        }
    }

    suspend fun open() = withContext(Dispatchers.Main.immediate) {
        lock.withLock {
            check(!closed) { "GoPro Bluetooth connection closed" }
            if (ready) return@withLock
            var pairingAttempted = false
            suspend fun connectOnce() {
                step("connect", 15_000) {
                    gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE,
                        BluetoothDevice.PHY_LE_1M_MASK, main)
                    gatt != null
                }
                val g = checkNotNull(gatt) { "GoPro disconnected" }
                val wasBonded = device.bondState == BluetoothDevice.BOND_BONDED
                if (!wasBonded) pairingAttempted = true
                pair(g)
                if (!wasBonded) delay(250)
                step("discover") { g.discoverServices() }
                subscribe(g, COMMAND_REPLY)
                subscribe(g, QUERY_REPLY)
                ready = true
            }
            try {
                connectOnce()
            } catch (first: Exception) {
                abortAttempt(first)
                if (closed || pairingAttempted) {
                    closed = true
                    throw first
                }
                delay(600)
                check(!closed) { "GoPro Bluetooth connection closed" }
                try {
                    connectOnce()
                } catch (second: Exception) {
                    release(second)
                    throw second
                }
            }
        }
    }

    private suspend fun pair(g: BluetoothGatt) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond() &&
            device.bondState == BluetoothDevice.BOND_NONE) {
            throw IOException("Enable GoPro App pairing on the HERO7, then connect again")
        }
        var pairingStarted = device.bondState == BluetoothDevice.BOND_BONDING
        val bonded = withTimeoutOrNull(45_000) {
            while (device.bondState != BluetoothDevice.BOND_BONDED) {
                if (gatt !== g) throw IOException("GoPro disconnected during pairing")
                when (device.bondState) {
                    BluetoothDevice.BOND_BONDING -> pairingStarted = true
                    BluetoothDevice.BOND_NONE -> if (pairingStarted) throw IOException("GoPro pairing was declined or failed")
                }
                delay(250)
            }
            true
        }
        if (bonded != true) throw IOException("GoPro pairing timed out. Accept the pairing prompt or pair using Quik.")
    }

    private fun characteristic(g: BluetoothGatt, uuid: UUID): BluetoothGattCharacteristic =
        g.getService(SERVICE)?.getCharacteristic(uuid)
            ?: throw IOException("Selected device is missing GoPro Bluetooth characteristic $uuid")

    @Suppress("DEPRECATION")
    private suspend fun subscribe(g: BluetoothGatt, uuid: UUID) {
        val ch = characteristic(g, uuid)
        val cccd = ch.getDescriptor(CCCD) ?: throw IOException("Missing GoPro notification descriptor")
        if (!g.setCharacteristicNotification(ch, true)) throw IOException("Could not enable GoPro notifications")
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        step("subscribe $uuid") {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, enable) == BluetoothGatt.GATT_SUCCESS
            else {
                cccd.value = enable
                g.writeDescriptor(cccd)
            }
        }
    }

    @Suppress("DEPRECATION")
    suspend fun exchange(query: Boolean, payload: ByteArray): ByteArray = withContext(Dispatchers.Main.immediate) {
        val packets = goProPackets(payload)
        lock.withLock {
            val g = checkNotNull(gatt) { "GoPro Bluetooth is disconnected" }
            check(ready)
            val ch = characteristic(g, if (query) QUERY else COMMAND)
            val waiter = CompletableDeferred<ByteArray>()
            reader = GoProPacketReader()
            replyCharacteristic = if (query) QUERY_REPLY else COMMAND_REPLY
            replyId = payload.first()
            reply = waiter
            try {
                withTimeoutOrNull(8000) {
                    for (bytes in packets) {
                        step("write ${ch.uuid}") {
                            val writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            if (Build.VERSION.SDK_INT >= 33) {
                                g.writeCharacteristic(ch, bytes, writeType) == BluetoothGatt.GATT_SUCCESS
                            } else {
                                ch.writeType = writeType
                                ch.value = bytes
                                g.writeCharacteristic(ch)
                            }
                        }
                    }
                    waiter.await()
                } ?: throw IOException("GoPro Bluetooth response timed out")
            } catch (e: Exception) {
                // Late responses on a timed-out connection cannot satisfy a later shutter request.
                release(e)
                throw e
            } finally {
                reply = null
                replyCharacteristic = null
            }
        }
    }

    fun close() {
        if (Looper.myLooper() == main.looper) release(IOException("GoPro Bluetooth connection closed"))
        else main.post { close() }
    }

    private fun abortAttempt(reason: Exception) {
        val old = gatt
        gatt = null
        ready = false
        att?.completeExceptionally(reason)
        reply?.completeExceptionally(reason)
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
    }

    private fun release(reason: Exception) {
        closed = true
        abortAttempt(reason)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0000fea6-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private fun characteristic(id: String) = UUID.fromString("b5f9$id-aa8d-11e3-9046-0002a5d5c51b")
        private val COMMAND = characteristic("0072")
        private val COMMAND_REPLY = characteristic("0073")
        private val QUERY = characteristic("0076")
        private val QUERY_REPLY = characteristic("0077")
    }
}

/** GoPro keeps its application packets at 20 bytes even if Android negotiates a larger ATT MTU. */
internal fun goProPackets(payload: ByteArray): List<ByteArray> {
    require(payload.size in 1..8191) { "Invalid GoPro message length" }
    var header = if (payload.size <= 19) byteArrayOf(payload.size.toByte())
        else byteArrayOf((0x20 or (payload.size shr 8)).toByte(), payload.size.toByte())
    var offset = 0
    var sequence = 0
    return buildList {
        while (offset < payload.size) {
            val end = minOf(payload.size, offset + 20 - header.size)
            add(header + payload.copyOfRange(offset, end))
            offset = end
            header = byteArrayOf((0x80 or (sequence++ and 15)).toByte())
        }
    }
}

internal class GoProPacketReader {
    private var buffer: ByteArray? = null
    private var offset = 0
    private var sequence = 0

    fun accept(packet: ByteArray): ByteArray? {
        require(packet.isNotEmpty()) { "Empty packet" }
        fun unsigned(index: Int): Int {
            require(index < packet.size) { "Truncated header" }
            return packet[index].toInt() and 255
        }
        val first = unsigned(0)
        var headerSize = 1
        if (first and 0x80 == 0) {
            val length = when (first shr 5) {
                0 -> first and 31
                1 -> { headerSize = 2; ((first and 31) shl 8) or unsigned(1) }
                2 -> { headerSize = 3; (unsigned(1) shl 8) or unsigned(2) }
                else -> throw IllegalArgumentException("Reserved packet type")
            }
            require(length > 0) { "Empty message" }
            buffer = ByteArray(length)
            offset = 0
            sequence = 0
        } else {
            // Subscribing can catch the tail of an earlier, unsolicited message.
            if (buffer == null) return null
            require((first and 15) == sequence) { "Missing continuation packet" }
            sequence = (sequence + 1) and 15
        }
        val message = checkNotNull(buffer)
        val count = packet.size - headerSize
        require(offset + count <= message.size) { "Message exceeded announced length" }
        packet.copyInto(message, offset, headerSize)
        offset += count
        if (offset < message.size) return null
        buffer = null
        return message
    }
}

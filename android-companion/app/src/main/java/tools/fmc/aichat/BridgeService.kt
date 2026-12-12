package tools.fmc.aichat

import android.Manifest
import android.app.*
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Android BLE bridge. The original ABI 1.4 / K-channel is kept as the default.
 * Full stock authentication is explicitly opt-in because it can conflict with Nothing X pairing.
 * All GATT writes and descriptor writes are serialized on the main thread.
 */
class BridgeService : Service() {
    companion object {
        const val EXTRA_RECONNECT = "reconnect"
        @Volatile var running = false
        @Volatile var state = "Bridge stopped"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var parser = WireCodec.Parser()
    private var gatt: BluetoothGatt? = null
    private var cmdWrite: BluetoothGattCharacteristic? = null
    private var shellWrite: BluetoothGattCharacteristic? = null
    private var sessionKey: ByteArray? = null
    private var handshake: FmcHandshake? = null
    private var channelConfirmed = false
    private var awaitingReadyAck = false
    private var firstStartCommand = true
    private var fatal = false
    private var connectionSerial = 0
    private var configuredMode = SecureConfig.MODE_K_CHANNEL
    private var negotiatedMtu = 23
    private var discoveryStarted = false

    private data class PacketPart(val c: BluetoothGattCharacteristic, val bytes: ByteArray)
    private val writeQueue = ArrayDeque<PacketPart>()
    private var writing = false
    private var writeRetry = 0
    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val shell = StringBuilder()
    private var promptId = 0
    private var expectedLength = 0
    private val prompt = java.io.ByteArrayOutputStream()
    private var responseSeq = 0
    private var responsePending = StringBuilder()
    private var responsePendingBytes = 0
    private var requestInProgress = false
    private val voice by lazy {
        WatchVoiceInput(
            this,
            onState = { phase ->
                sendApp(byteArrayOf(0x40, phase.toByte()))
                status(when (phase) {
                    WatchVoiceInput.LISTENING -> "Speak now…"
                    WatchVoiceInput.RECOGNIZING -> "Transcribing…"
                    else -> "Connecting watch audio…"
                })
            },
            onResult = { text ->
                sendVoiceText(text)
                status("Check the transcript on your watch")
            },
            onError = { message ->
                sendApp(byteArrayOf(0x40, 0))
                sendApp(byteArrayOf(0x4F) + message.take(40).toByteArray(StandardCharsets.UTF_8))
                status("Voice input: ${message.take(80)}")
            },
        )
    }

    private val cmdW = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    private val cmdN = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    private val shellW = UUID.fromString("77d4ff01-2fe2-2334-0d35-9ccd078f529c")
    private val shellN = UUID.fromString("77d4ff02-2fe2-2334-0d35-9ccd078f529c")
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
        startForeground(42, notification("Connecting to the watch…"))
        configuredMode = SecureConfig.connectionMode(this)
        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (firstStartCommand) {
            firstStartCommand = false
        } else if (intent?.getBooleanExtra(EXTRA_RECONNECT, false) == true ||
            configuredMode != SecureConfig.connectionMode(this)) {
            restartConnection()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        connectionSerial++
        runCatching { voice.cancel() }
        handler.removeCallbacksAndMessages(null)
        gatt?.let {
            disconnectGatt(it)
            closeGatt(it)
        }
        worker.shutdownNow()
        state = "Bridge stopped"
        super.onDestroy()
    }

    private fun createChannel() = (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        .createNotificationChannel(NotificationChannel("bridge", "CMF AI Chat bridge", NotificationManager.IMPORTANCE_LOW))

    private fun notification(text: String): Notification {
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "bridge")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("CMF AI Chat")
            .setContentText(text)
            .setOngoing(true).setContentIntent(pending).build()
    }

    private fun status(text: String) {
        state = text
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(42, notification(text))
    }

    private fun restartConnection() {
        ++connectionSerial
        fatal = false
        gatt?.let {
            disconnectGatt(it)
            closeGatt(it)
        }
        gatt = null
        configuredMode = SecureConfig.connectionMode(this)
        clearSession()
        connect()
    }

    private fun clearSession() {
        parser = WireCodec.Parser()
        sessionKey = null
        handshake = null
        channelConfirmed = false
        awaitingReadyAck = false
        negotiatedMtu = 23
        discoveryStarted = false
        cmdWrite = null
        shellWrite = null
        notifyQueue.clear()
        shell.clear()
        writeQueue.clear()
        writing = false
        writeRetry = 0
    }

    private fun connect() {
        if (fatal) return
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            status("Allow Bluetooth, then tap Save and start")
            return
        }
        val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter?.bondedDevices?.firstOrNull { it.name?.contains("CMF Watch", true) == true }
        if (device == null) {
            status("No CMF watch found among paired Bluetooth devices")
            return
        }
        status("Connecting to ${device.name}")
        try {
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            failConnection("Could not start the BLE connection (${e.javaClass.simpleName})")
        }
    }

    private fun failConnection(reason: String) {
        fatal = true
        status("BLE error: $reason. Tap Save and start to retry.")
        gatt?.let(::disconnectGatt)
    }

    private fun disconnectGatt(g: BluetoothGatt) {
        try {
            g.disconnect()
        } catch (_: SecurityException) {
            // Android can revoke Bluetooth access while the bridge is running.
        }
    }

    private fun closeGatt(g: BluetoothGatt) {
        try {
            g.close()
        } catch (_: SecurityException) {
            // The connection can no longer be managed without Bluetooth access.
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            handler.post {
                if (g !== gatt) { closeGatt(g); return@post }
                if (newState == BluetoothProfile.STATE_CONNECTED && statusCode == BluetoothGatt.GATT_SUCCESS) {
                    status("BLE connected. Requesting MTU…")
                    val ok = try {
                        g.requestMtu(247)
                    } catch (_: SecurityException) {
                        failConnection("Bluetooth permission is required")
                        return@post
                    }
                    if (!ok) discoverOnce(g)
                    else handler.postDelayed({ if (g === gatt && !discoveryStarted) discoverOnce(g) }, 3000)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || statusCode != BluetoothGatt.GATT_SUCCESS) {
                    closeGatt(g)
                    gatt = null
                    ++connectionSerial
                    clearSession()
                    if (!fatal) {
                        status("BLE disconnected ($statusCode). Retrying in 4 seconds…")
                        handler.postDelayed({ if (!fatal && gatt == null) connect() }, 4000)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (statusCode == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu.coerceAtLeast(23)
                discoverOnce(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    failConnection("Service discovery failed ($statusCode)")
                    return@post
                }
                fun find(id: UUID) = g.services.asSequence()
                    .flatMap { it.characteristics.asSequence() }.firstOrNull { it.uuid == id }
                cmdWrite = find(cmdW)
                shellWrite = find(shellW)
                val commandNotify = find(cmdN)
                val shellNotify = find(shellN)
                if (cmdWrite == null || shellWrite == null || commandNotify == null || shellNotify == null) {
                    failConnection("Missing FFF1/FFF2 or shell 77d4ff01/02 characteristics")
                    return@post
                }
                notifyQueue.clear()
                notifyQueue.addLast(commandNotify)
                notifyQueue.addLast(shellNotify)
                enableNextNotification(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    failConnection("CCCD ${descriptor.characteristic.uuid}: $statusCode")
                } else enableNextNotification(g)
            }
        }

        @Deprecated("legacy callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val bytes = c.value?.clone() ?: return
            handler.post { if (g === gatt) changed(c.uuid, bytes) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val bytes = value.clone()
            handler.post { if (g === gatt) changed(c.uuid, bytes) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, statusCode: Int) {
            handler.post {
                if (g !== gatt) return@post
                writing = false
                if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                    if (writeQueue.isNotEmpty()) writeQueue.removeFirst()
                    writeRetry = 0
                    pumpWrites()
                } else retryWrite("GATT write status=$statusCode")
            }
        }
    }

    private fun discoverOnce(g: BluetoothGatt) {
        if (discoveryStarted || g !== gatt) return
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            failConnection("Bluetooth permission is required")
            return
        }
        discoveryStarted = true
        if (!g.discoverServices()) failConnection("Could not start BLE service discovery")
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            failConnection("Bluetooth permission is required")
            return
        }
        val c = notifyQueue.removeFirstOrNull()
        if (c == null) {
            startProtocol()
            return
        }
        if (!g.setCharacteristicNotification(c, true)) {
            failConnection("Could not enable BLE notifications for ${c.uuid}")
            return
        }
        val d = c.getDescriptor(cccd)
        if (d == null) {
            failConnection("Missing CCCD for ${c.uuid}")
            return
        }
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        if (!ok) failConnection("Could not write CCCD for ${c.uuid}")
    }

    private fun startProtocol() {
        if (configuredMode == SecureConfig.MODE_STOCK_HANDSHAKE) {
            val io = object : FmcHandshake.Io {
                override fun writeShell(value: ByteArray) {
                    val c = shellWrite ?: return failConnection("Shell write characteristic unavailable")
                    enqueue(c, value)
                }
                override fun writeCommand(frame: ByteArray) {
                    val c = cmdWrite ?: return failConnection("Command channel unavailable")
                    enqueue(c, frame)
                }
                override fun status(phase: String) { this@BridgeService.status("Pairing: $phase") }
                override fun saveAuthKey(authKey: ByteArray) {
                    SecureConfig.saveWatchAuthKey(this@BridgeService, authKey)
                }
                override fun connected(sessionKey: ByteArray, pingPayload: ByteArray) {
                    this@BridgeService.sessionKey = sessionKey
                    handlePingReply(pingPayload)
                }
                override fun failed(message: String) {
                    failConnection("Handshake failed: $message. If the saved key is invalid, clear it in settings.")
                }
            }
            val hs = FmcHandshake(io)
            handshake = hs
            hs.begin(SecureConfig.watchAuthKey(this))
            armHandshakeTimeout(hs)
        } else {
            status("K channel: requesting GETSECRET")
            val c = shellWrite ?: return failConnection("Shell write characteristic unavailable")
            enqueue(c, "AT GETSECRET\r\n".toByteArray(StandardCharsets.US_ASCII))
            val serial = connectionSerial
            handler.postDelayed({
                if (serial == connectionSerial && sessionKey == null && !fatal) {
                    failConnection("No GETSECRET response on the K channel")
                }
            }, 9000)
        }
    }

    private fun armHandshakeTimeout(hs: FmcHandshake) {
        val step = hs.stage
        val serial = connectionSerial
        if (step == FmcHandshake.Stage.READY || step == FmcHandshake.Stage.FAILED) return
        handler.postDelayed({
            if (serial == connectionSerial && handshake === hs && hs.stage == step && !fatal) hs.timedOut()
        }, 9000)
    }

    private fun changed(uuid: UUID, data: ByteArray) {
        if (fatal) return
        if (configuredMode == SecureConfig.MODE_STOCK_HANDSHAKE) {
            val hs = handshake ?: return
            if (hs.stage != FmcHandshake.Stage.READY) {
                val before = hs.stage
                if (uuid == shellN) hs.onShellNotification(data)
                else if (uuid == cmdN) hs.onCommandNotification(data)
                if (hs.stage != before) armHandshakeTimeout(hs)
                return
            }
        }
        if (uuid == shellN) {
            if (configuredMode != SecureConfig.MODE_K_CHANNEL || sessionKey != null) return
            shell.append(String(data, StandardCharsets.US_ASCII))
            if (shell.length > 1024) { failConnection("Shell reply is too long"); return }
            val match = Regex("GETSECRET:([0-9A-Fa-f]{32}),OK").find(shell)
            if (match != null) {
                sessionKey = FmcWire.hexDecode(match.groupValues[1])
                shell.clear()
                status("K channel: checking the connection")
                sendFrame(0x90A7, byteArrayOf(0))
                val serial = connectionSerial
                handler.postDelayed({
                    if (serial == connectionSerial && !channelConfirmed && !fatal) {
                        failConnection("K channel did not acknowledge PING. Try Full handshake.")
                    }
                }, 9000)
            }
            return
        }
        if (uuid != cmdN) return
        parser.feed(data).forEach { (command, encrypted) ->
            val plain = sessionKey?.let { WireCodec.open(it, encrypted) } ?: return@forEach
            when (command) {
                0xB0A7, 0xA0A7 -> handlePingReply(plain)
                0xB0A5, 0xA0A5 -> handleMessageReply(plain)
                0xB0A6, 0xA0A6 -> if (plain.size >= 3) handleApp(plain.copyOfRange(2, plain.size))
            }
        }
    }

    private fun handlePingReply(data: ByteArray) {
        if (data.size < 3 || (data[0].toInt() and 255) != 0) {
            failConnection("FMC PING returned an invalid response")
            return
        }
        channelConfirmed = true
        val runningSlot = data[1].toInt() and 0xFF
        val appFlags = data[2].toInt() and 0xFF
        if (runningSlot == 0xFF || appFlags and 1 == 0) {
            status("BLE ready. Open ai-chat on the watch.")
        } else {
            status("BLE ready. Checking ai-chat…")
            sendReady()
        }
    }

    private fun handleMessageReply(data: ByteArray) {
        if (!awaitingReadyAck || data.isEmpty()) return
        awaitingReadyAck = false
        status(when (data[0].toInt() and 0xFF) {
            0 -> "Connected to ai-chat"
            7 -> "Open ai-chat on the watch"
            8 -> "Watch receive queue is full"
            9 -> "A system screen is covering ai-chat"
            else -> "Watch rejected the packet (code ${data[0].toInt() and 0xFF})"
        })
    }

    private fun sendReady() {
        awaitingReadyAck = true
        sendApp(byteArrayOf(0x20))
    }

    private fun handleApp(data: ByteArray) {
        if (data.isEmpty()) return
        when (data[0].toInt() and 0xFF) {
            0x01 -> sendReady()
            0x10 -> {
                if (data.size < 4) return
                promptId = data[1].toInt() and 255
                expectedLength = (data[2].toInt() and 255) or ((data[3].toInt() and 255) shl 8)
                prompt.reset()
            }
            0x11 -> if (data.size > 3 && (data[1].toInt() and 255) == promptId) {
                prompt.write(data, 3, data.size - 3)
            }
            0x12 -> if (data.size > 1 && (data[1].toInt() and 255) == promptId) {
                val text = prompt.toString("UTF-8")
                if (prompt.size() != expectedLength) sendError("Incomplete prompt")
                else ask(promptId, text)
            }
            0x40 -> voice.start()
            0x41 -> voice.stop()
        }
    }

    private fun sendVoiceText(text: String) {
        val clipped = clipUtf8(text.trim(), 280)
        if (clipped.isEmpty()) {
            sendApp(byteArrayOf(0x4F) + "No speech detected".toByteArray(StandardCharsets.UTF_8))
            return
        }
        sendApp(byteArrayOf(0x41, (clipped.size and 255).toByte(), (clipped.size ushr 8).toByte()))
        var offset = 0
        var seq = 0
        while (offset < clipped.size) {
            var end = (offset + 120).coerceAtMost(clipped.size)
            while (end > offset && end < clipped.size && (clipped[end].toInt() and 0xC0) == 0x80) end--
            sendApp(byteArrayOf(0x42, seq++.toByte()) + clipped.copyOfRange(offset, end))
            offset = end
        }
        sendApp(byteArrayOf(0x43))
    }

    private fun clipUtf8(text: String, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(maxBytes)
        for (ch in text) {
            val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
            if (out.size() + bytes.size > maxBytes) break
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun ask(id: Int, text: String) {
        if (requestInProgress) {
            sendError("Wait for the current reply to finish")
            return
        }
        requestInProgress = true
        responseSeq = 0
        responsePending = StringBuilder()
        responsePendingBytes = 0
        sendApp(byteArrayOf(0x30, id.toByte()))
        status("Waiting for DeepSeek…")
        worker.execute {
            runCatching {
                DeepSeekClient(this).stream(text) { delta -> queueText(id, delta) }
                flushText(id)
                sendApp(byteArrayOf(0x32, id.toByte()))
                handler.post { status("BLE bridge ready") }
            }.onFailure {
                sendError(it.message ?: "DeepSeek error")
                handler.post { status("DeepSeek error: ${it.message?.take(80)}") }
            }
            handler.post { requestInProgress = false }
        }
    }

    private fun queueText(id: Int, text: String) {
        text.forEach { ch ->
            val size = ch.toString().toByteArray(StandardCharsets.UTF_8).size
            if (responsePendingBytes + size > 120) flushText(id)
            responsePending.append(ch)
            responsePendingBytes += size
            if (ch == '\n' || responsePendingBytes >= 96) flushText(id)
        }
    }

    private fun flushText(id: Int) {
        if (responsePending.isEmpty()) return
        val raw = responsePending.toString().toByteArray(StandardCharsets.UTF_8)
        sendApp(byteArrayOf(0x31, id.toByte(), responseSeq++.toByte()) + raw)
        responsePending = StringBuilder()
        responsePendingBytes = 0
    }

    private fun sendError(message: String) {
        sendApp(byteArrayOf(0x3F) + message.take(32).toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendApp(data: ByteArray) = sendFrame(0x90A5, byteArrayOf(0xFF.toByte()) + data)
    private fun sendFrame(command: Int, payload: ByteArray) {
        val key = sessionKey ?: return
        val characteristic = cmdWrite ?: return
        enqueue(characteristic, WireCodec.frame(key, command, payload))
    }

    /** GATT single write payload <= ATT MTU-3, preserve byte order across multi-write frames. */
    private fun enqueue(characteristic: BluetoothGattCharacteristic, frame: ByteArray) {
        handler.post {
            if (fatal || gatt == null) return@post
            val chunkSize = (negotiatedMtu - 3).coerceAtLeast(20)
            var offset = 0
            while (offset < frame.size) {
                val end = (offset + chunkSize).coerceAtMost(frame.size)
                writeQueue.addLast(PacketPart(characteristic, frame.copyOfRange(offset, end)))
                offset = end
            }
            pumpWrites()
        }
    }

    private fun pumpWrites() {
        if (writing || fatal) return
        val item = writeQueue.firstOrNull() ?: return
        val currentGatt = gatt ?: return
        writing = true
        val code = try {
            if (Build.VERSION.SDK_INT >= 33) {
                currentGatt.writeCharacteristic(item.c, item.bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                item.c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                item.c.value = item.bytes
                @Suppress("DEPRECATION")
                if (currentGatt.writeCharacteristic(item.c)) BluetoothStatusCodes.SUCCESS else BluetoothStatusCodes.ERROR_UNKNOWN
            }
        } catch (_: SecurityException) {
            writing = false
            failConnection("Bluetooth permission is required")
            return
        } catch (_: Exception) {
            BluetoothStatusCodes.ERROR_UNKNOWN
        }
        if (code != BluetoothStatusCodes.SUCCESS) {
            writing = false
            retryWrite("writeCharacteristic: $code")
        }
    }

    private fun retryWrite(reason: String) {
        if (++writeRetry > 3) {
            failConnection("BLE write failed: $reason")
            return
        }
        handler.postDelayed({ if (!fatal) pumpWrites() }, 180L * writeRetry)
    }
}

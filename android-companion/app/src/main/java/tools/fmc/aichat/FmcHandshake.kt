package tools.fmc.aichat

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TimeZone
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * FMC Watch Pro 2 stock pairing and authentication (not ABI 1.4 K-channel).
 * The BLE transport owns the GATT operation queue and must serialize writes.
 * Tested as a JVM state machine, NOT validated on physical hardware.
 * Reference: https://github.com/joshuapassos/CMF-Watch-Pro-2-BLE-Protocol
 */
class FmcHandshake(
    private val io: Io,
    private val phoneModel: String = "AI Chat Android",
    private val rng: SecureRandom = SecureRandom()
) {
    interface Io {
        /** Write "AT GETSECRET\\r\\n" to shell characteristic 77D4FF01. */
        fun writeShell(value: ByteArray)
        /** Enqueue a complete framed packet on FFF2, with GATT MTU fragmentation if needed. */
        fun writeCommand(frame: ByteArray)
        /** Only non-sensitive progress information. */
        fun status(phase: String)
        /** Caller stores authKey securely after successful first pairing. */
        fun saveAuthKey(authKey: ByteArray)
        /** Called ONLY after an authenticated PING reply from app stub. */
        fun connected(sessionKey: ByteArray, pingPayload: ByteArray)
        fun failed(message: String)
    }

    enum class Stage { IDLE, SECRET, PAIR_REPLY, WATCH_MAC, NONCE, CONFIRM, PING, READY, FAILED }
    var stage: Stage = Stage.IDLE
        private set

    private val shellBuf = StringBuilder()
    private val frames = FmcWire.Parser()
    private var secret: ByteArray? = null
    private var rnd1: ByteArray? = null
    private var authKey: ByteArray? = null
    private var sessionKey: ByteArray? = null

    /** Existing authKey allows stock reconnect without new pairing. Exactly 16 bytes. */
    fun begin(existingAuthKey: ByteArray? = null) {
        require(stage == Stage.IDLE || stage == Stage.FAILED)
        shellBuf.clear()
        frames.reset()
        secret = null
        rnd1 = null
        sessionKey = null
        authKey = existingAuthKey?.clone()
        if (existingAuthKey != null) {
            require(existingAuthKey.size == 16)
            startName()
        } else {
            stage = Stage.SECRET
            io.status("Reading the watch key")
            io.writeShell("AT GETSECRET\r\n".toByteArray(Charsets.US_ASCII))
        }
    }

    /** Shell notifications can be fragmented; never log GETSECRET contents. */
    fun onShellNotification(bytes: ByteArray) {
        if (stage != Stage.SECRET) return
        shellBuf.append(bytes.toString(Charsets.US_ASCII))
        if (shellBuf.length > 1024) {
            fail("Shell reply is too long")
            return
        }
        val match = Regex("GETSECRET:([0-9a-fA-F]{32}),OK").find(shellBuf)
        if (match != null) {
            secret = FmcWire.hexDecode(match.groupValues[1])
            shellBuf.clear()
            startPair()
        }
    }

    /** Command notifications FFF1; parser handles partial notifications. */
    fun onCommandNotification(bytes: ByteArray) {
        if (stage == Stage.FAILED || stage == Stage.IDLE || stage == Stage.READY) return
        try {
            for (frame in frames.feed(bytes)) onFrame(frame)
        } catch (e: Exception) {
            fail("Could not encode the packet (${e.javaClass.simpleName})")
        }
    }

    /** Call when the current handshake step has exceeded your app's deadline. */
    fun timedOut() {
        if (stage != Stage.READY && stage != Stage.IDLE && stage != Stage.FAILED) {
            fail("The watch did not respond at step $stage")
        }
    }

    private fun startPair() {
        val s = secret ?: return fail("The watch did not send its pairing secret")
        val r1 = ByteArray(16).also(rng::nextBytes)
        rnd1 = r1
        stage = Stage.PAIR_REPLY
        io.status("Starting pairing")
        io.writeCommand(FmcWire.frame(0x8047, r1 + FmcWire.sha256(r1 + s), key = null))
    }

    private fun startName() {
        stage = Stage.WATCH_MAC
        io.status("Confirming the connection")
        val bytes = byteArrayOf(0xA5.toByte()) + phoneModel.toByteArray(Charsets.UTF_8)
        io.writeCommand(FmcWire.frame(0x8049, bytes, authKey))
    }

    private fun onFrame(packet: FmcWire.Packet) {
        if (packet.cmd1 != 0xFFFF) return
        if (packet.cmd2 == 0xA061) return fail("The watch rejected authentication")
        when (stage) {
            Stage.PAIR_REPLY -> if (packet.cmd2 == 0x0048) {
                val b = packet.body
                val s = secret ?: return fail("Missing pairing secret")
                val r1 = rnd1 ?: return fail("Missing pairing challenge")
                if (b.size != 48) return fail("Invalid pairing response length")
                val r2 = b.copyOfRange(0, 16)
                val sign = b.copyOfRange(16, 48)
                if (!MessageDigest.isEqual(sign, FmcWire.sha256(r2 + s))) {
                    return fail("Invalid watch signature")
                }
                authKey = FmcWire.sha256(r1 + r2 + s).copyOf(16)
                startName()
            }
            Stage.WATCH_MAC -> if (packet.cmd2 == 0x0049) {
                val plain = FmcWire.open(packet.body, authKey ?: return fail("Missing authentication key")) ?: return
                if (plain.isEmpty()) return fail("Empty AUTH_WATCH_MAC response")
                stage = Stage.NONCE
                io.status("Negotiating the session key")
                io.writeCommand(FmcWire.frame(0x804B, byteArrayOf(0xA5.toByte()), authKey))
            }
            Stage.NONCE -> if (packet.cmd2 == 0x004C) {
                val nonce = FmcWire.open(packet.body, authKey ?: return fail("Missing authentication key")) ?: return fail("Could not decrypt the nonce")
                if (nonce.isEmpty() || nonce.size > 64) return fail("Invalid nonce")
                sessionKey = FmcWire.sha256(nonce + (authKey ?: return)).copyOf(16)
                stage = Stage.CONFIRM
                io.status("Confirming the session")
                io.writeCommand(FmcWire.frame(0x804D, byteArrayOf(0xA5.toByte()), sessionKey))
            }
            Stage.CONFIRM -> if (packet.cmd2 == 0x0004) {
                FmcWire.open(packet.body, sessionKey ?: return fail("Missing session key")) ?: return fail("Could not confirm the session")
                // A valid encrypted/CRC-authenticated reply confirms the new session.
                stage = Stage.PING
                io.status("Checking FMC App Loader")
                // Send TIME first, which is mandatory for stock post-auth activity.
                val now = System.currentTimeMillis()
                val ts = (now / 1000).toInt()
                val tz = TimeZone.getDefault().getOffset(now)
                val time = FmcWire.be32(ts) + FmcWire.be32(tz)
                io.writeCommand(FmcWire.frame(0x8004, time, sessionKey))
                io.writeCommand(FmcWire.frame(0x90A7, byteArrayOf(0x00), sessionKey))
            }
            Stage.PING -> if (packet.cmd2 == 0xA0A7 || packet.cmd2 == 0xB0A7) {
                // The host stub returns an authenticated reply, not just a BLE write ACK.
                val plain = FmcWire.open(packet.body, sessionKey ?: return fail("Missing session key"))
                    ?: return fail("Could not decrypt PING")
                if (plain.size < 3 || (plain[0].toInt() and 0xFF) != 0) {
                    return fail("FMC PING rejected (length=${plain.size}, code=${plain.firstOrNull()?.toInt()?.and(255)})")
                }
                stage = Stage.READY
                authKey?.let(io::saveAuthKey)
                io.status("Connected to the watch app channel")
                io.connected(sessionKey!!.clone(), plain)
            }
            else -> Unit
        }
    }

    private fun fail(reason: String) {
        stage = Stage.FAILED
        io.failed(reason)
    }
}

/** Wire-format helpers; single-chunk control frames only. */
object FmcWire {
    private val iv = byteArrayOf(0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57,
        0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5A)
    data class Packet(val cmd1: Int, val cmd2: Int, val body: ByteArray)
    fun be32(x: Int) = byteArrayOf((x ushr 24).toByte(), (x ushr 16).toByte(),
        (x ushr 8).toByte(), x.toByte())
    private fun be16(x: Int) = byteArrayOf((x ushr 8).toByte(), x.toByte())
    fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    fun hexDecode(hex: String) = ByteArray(hex.length / 2) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    private fun crc(b: ByteArray): ByteArray {
        val n = CRC32().apply { update(b) }.value.toInt()
        return byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())
    }
    fun seal(body: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(body + crc(body))
    }
    fun open(body: ByteArray, key: ByteArray): ByteArray? {
        if (key.size != 16 || body.isEmpty() || body.size % 16 != 0) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val raw = cipher.doFinal(body)
            if (raw.size < 4) return null
            val data = raw.copyOfRange(0, raw.size - 4)
            if (!MessageDigest.isEqual(crc(data), raw.copyOfRange(raw.size - 4, raw.size))) null else data
        } catch (_: Exception) { null }
    }
    fun frame(cmd2: Int, data: ByteArray, key: ByteArray?, cmd1: Int = 0xFFFF): ByteArray {
        val wire = if (key == null) data else seal(data, key)
        // Plaintext pair frames count four CRC bytes but do not append them on wire.
        val announcedLength = wire.size + if (key == null) 4 else 0
        return byteArrayOf(0xF5.toByte()) + be16(announcedLength) + be16(cmd1) +
            be16(1) + be16(1) + be16(cmd2) + wire
    }
    class Parser {
        private val buf = ByteArrayOutputStream()
        fun reset() = buf.reset()
        fun feed(data: ByteArray): List<Packet> {
            buf.write(data)
            val b = buf.toByteArray()
            val out = ArrayList<Packet>()
            var pos = 0
            while (pos + 11 <= b.size) {
                if ((b[pos].toInt() and 255) != 0xF5) { pos++; continue }
                val len = ((b[pos+1].toInt() and 255) shl 8) or (b[pos+2].toInt() and 255)
                val cmd1 = ((b[pos+3].toInt() and 255) shl 8) or (b[pos+4].toInt() and 255)
                val count = ((b[pos+5].toInt() and 255) shl 8) or (b[pos+6].toInt() and 255)
                val idx = ((b[pos+7].toInt() and 255) shl 8) or (b[pos+8].toInt() and 255)
                val cmd2 = ((b[pos+9].toInt() and 255) shl 8) or (b[pos+10].toInt() and 255)
                val bodyLen = if (cmd1 == 0xFFFF && (cmd2 == 0x0048 || cmd2 == 0x8047)) len - 4 else len
                if (bodyLen < 0 || bodyLen > 8192 || count != 1 || idx != 1) { pos++; continue }
                if (pos + 11 + bodyLen > b.size) break
                out.add(Packet(cmd1, cmd2, b.copyOfRange(pos+11, pos+11+bodyLen)))
                pos += 11+bodyLen
            }
            buf.reset()
            if (pos < b.size) {
                val rem = b.copyOfRange(pos, b.size)
                if (rem.size <= 8192) buf.write(rem)
            }
            return out
        }
    }
}

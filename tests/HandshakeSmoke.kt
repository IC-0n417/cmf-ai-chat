package tools.fmc.aichat

/** JVM-only synthetic peer; deliberately tests cryptography and all state transitions. */
fun main() {
    val secret = ByteArray(16) { (it * 7 + 11).toByte() }
    val rnd2 = ByteArray(16) { (it * 3 + 19).toByte() }
    val nonce = ByteArray(16) { (it * 5 + 27).toByte() }
    var authKey: ByteArray? = null
    var sessionKey: ByteArray? = null
    var completed = false
    lateinit var handshake: FmcHandshake
    val outgoing = ArrayDeque<ByteArray>()
    val io = object : FmcHandshake.Io {
        override fun writeShell(value: ByteArray) {
            check(value.toString(Charsets.US_ASCII) == "AT GETSECRET\r\n")
        }
        override fun writeCommand(frame: ByteArray) { outgoing.add(frame) }
        override fun status(phase: String) { println("stage: $phase") }
        override fun saveAuthKey(key: ByteArray) { check(key.contentEquals(authKey)) }
        override fun connected(key: ByteArray, pingPayload: ByteArray) {
            check(key.contentEquals(sessionKey))
            check(pingPayload.contentEquals(byteArrayOf(0, 0xFF.toByte(), 0)))
            completed = true
        }
        override fun failed(message: String) { error("Handshake failed: $message") }
    }
    handshake = FmcHandshake(io, "Test")
    handshake.begin()
    val secretReply = "GETSECRET:${secret.joinToString("") { "%02x".format(it.toInt() and 255) }},OK"
    handshake.onShellNotification(secretReply.substring(0, 13).toByteArray())
    handshake.onShellNotification(secretReply.substring(13).toByteArray())
    fun next(cmd: Int, key: ByteArray? = null): ByteArray {
        val parsed = FmcWire.Parser().feed(outgoing.removeFirst()).single()
        check(parsed.cmd2 == cmd) { "Expected $cmd found ${parsed.cmd2}" }
        return if (key == null) parsed.body else FmcWire.open(parsed.body, key) ?: error("Cannot decrypt")
    }
    val first = next(0x8047)
    check(first.size == 48)
    val rnd1 = first.copyOfRange(0, 16)
    check(first.copyOfRange(16, 48).contentEquals(FmcWire.sha256(rnd1 + secret)))
    authKey = FmcWire.sha256(rnd1 + rnd2 + secret).copyOf(16)
    val reply = FmcWire.frame(0x0048, rnd2 + FmcWire.sha256(rnd2 + secret), null)
    handshake.onCommandNotification(reply.copyOfRange(0, 18))
    handshake.onCommandNotification(reply.copyOfRange(18, reply.size))
    check(next(0x8049, authKey)[0] == 0xA5.toByte())
    handshake.onCommandNotification(FmcWire.frame(0x0049, byteArrayOf(0xA5.toByte()), authKey))
    check(next(0x804B, authKey).contentEquals(byteArrayOf(0xA5.toByte())))
    handshake.onCommandNotification(FmcWire.frame(0x004C, nonce, authKey))
    sessionKey = FmcWire.sha256(nonce + authKey).copyOf(16)
    check(next(0x804D, sessionKey).contentEquals(byteArrayOf(0xA5.toByte())))
    handshake.onCommandNotification(FmcWire.frame(0x0004, byteArrayOf(0), sessionKey))
    check(next(0x8004, sessionKey).size == 8)
    check(next(0x90A7, sessionKey).contentEquals(byteArrayOf(0x00)))
    handshake.onCommandNotification(FmcWire.frame(0xA0A7, byteArrayOf(0x00, 0xFF.toByte(), 0), sessionKey))
    check(completed && handshake.stage == FmcHandshake.Stage.READY)
    println("PASS: full first pairing + key verification + nonce + TIME + PING")
}

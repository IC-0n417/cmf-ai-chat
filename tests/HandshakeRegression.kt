package tools.fmc.aichat

private fun checkFrameAndCrc() {
    val key = ByteArray(16) { (it + 2).toByte() }
    val raw = "Привет, CMF Watch 2!".toByteArray(Charsets.UTF_8)
    val frame = WireCodec.frame(key, 0x90A5, raw)
    val parser = WireCodec.Parser()
    val fragments = listOf(frame.copyOfRange(0, 6), frame.copyOfRange(6, 19), frame.copyOfRange(19, frame.size))
    check(parser.feed(fragments[0]).isEmpty())
    check(parser.feed(fragments[1]).isEmpty())
    val result = parser.feed(fragments[2]).single()
    check(result.first == 0x90A5)
    check(WireCodec.open(key, result.second)?.contentEquals(raw) == true)
    val corrupted = result.second.clone()
    corrupted[0] = (corrupted[0].toInt() xor 1).toByte()
    check(WireCodec.open(key, corrupted) == null)
}

private fun checkReconnectAndFailure() {
    val auth = ByteArray(16) { (it + 1).toByte() }
    val nonce = ByteArray(16) { (it + 31).toByte() }
    val outgoing = ArrayDeque<ByteArray>()
    var ready = false
    var failure = ""
    val io = object : FmcHandshake.Io {
        override fun writeShell(value: ByteArray) { error("Reconnect must skip shell") }
        override fun writeCommand(frame: ByteArray) { outgoing.add(frame) }
        override fun status(phase: String) { }
        override fun saveAuthKey(authKey: ByteArray) { check(authKey.contentEquals(auth)) }
        override fun connected(sessionKey: ByteArray, pingPayload: ByteArray) {
            check(sessionKey.contentEquals(FmcWire.sha256(nonce + auth).copyOf(16)))
            check(pingPayload.contentEquals(byteArrayOf(0, 0xFF.toByte(), 0)))
            ready = true
        }
        override fun failed(message: String) { failure = message }
    }
    val handshake = FmcHandshake(io)
    fun take(expected: Int, key: ByteArray): ByteArray {
        val packet = FmcWire.Parser().feed(outgoing.removeFirst()).single()
        check(packet.cmd2 == expected)
        return FmcWire.open(packet.body, key) ?: error("Bad encryption for $expected")
    }
    handshake.begin(auth)
    check(take(0x8049, auth)[0] == 0xA5.toByte())
    handshake.onCommandNotification(FmcWire.frame(0x0049, byteArrayOf(0xA5.toByte()), auth))
    check(take(0x804B, auth).contentEquals(byteArrayOf(0xA5.toByte())))
    handshake.onCommandNotification(FmcWire.frame(0x004C, nonce, auth))
    val session = FmcWire.sha256(nonce + auth).copyOf(16)
    check(take(0x804D, session).contentEquals(byteArrayOf(0xA5.toByte())))
    handshake.onCommandNotification(FmcWire.frame(0x0004, byteArrayOf(0), session))
    check(take(0x8004, session).size == 8)
    check(take(0x90A7, session).contentEquals(byteArrayOf(0)))
    handshake.onCommandNotification(FmcWire.frame(0xB0A7, byteArrayOf(0, 0xFF.toByte(), 0), session))
    check(ready && handshake.stage == FmcHandshake.Stage.READY)
    check(failure.isEmpty())

    val hs = FmcHandshake(io)
    hs.begin(auth)
    hs.timedOut()
    check(hs.stage == FmcHandshake.Stage.FAILED && failure.contains("WATCH_MAC"))
}

fun main() {
    checkFrameAndCrc()
    checkReconnectAndFailure()
    println("PASS: frame fragmentation, CRC reject, saved-key reconnect, timeout")
}

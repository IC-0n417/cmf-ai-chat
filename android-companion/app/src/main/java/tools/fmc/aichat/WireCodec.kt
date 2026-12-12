package tools.fmc.aichat

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object WireCodec {
    private val protocolIv = byteArrayOf(0x50,0x51,0x52,0x53,0x54,0x55,0x56,0x57,0x60,0x61,0x62,0x63,0x64,0x65,0x66,0x5A)

    fun seal(key: ByteArray, plain: ByteArray): ByteArray {
        val crc = CRC32().apply { update(plain) }.value.toInt()
        val body = ByteBuffer.allocate(plain.size + 4).order(ByteOrder.LITTLE_ENDIAN).put(plain).putInt(crc).array()
        return Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(protocolIv)); doFinal(body)
        }
    }

    fun open(key: ByteArray, encrypted: ByteArray): ByteArray? = runCatching {
        val body = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(protocolIv)); doFinal(encrypted)
        }
        require(body.size >= 4)
        val plain = body.copyOfRange(0, body.size - 4)
        val expected = ByteBuffer.wrap(body, body.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val actual = CRC32().apply { update(plain) }.value.toInt()
        require(expected == actual)
        plain
    }.getOrNull()

    fun frame(key: ByteArray, command: Int, payload: ByteArray): ByteArray {
        val body = seal(key, payload)
        return ByteBuffer.allocate(11 + body.size).order(ByteOrder.BIG_ENDIAN)
            .put(0xF5.toByte()).putShort(body.size.toShort()).putShort(0xFFFF.toShort())
            .putShort(1).putShort(1).putShort(command.toShort()).put(body).array()
    }

    class Parser {
        private var buffer = ByteArray(0)
        fun feed(data: ByteArray): List<Pair<Int, ByteArray>> {
            buffer += data
            val out = mutableListOf<Pair<Int, ByteArray>>()
            while (true) {
                val start = buffer.indexOf(0xF5.toByte())
                if (start < 0) { buffer = ByteArray(0); break }
                if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
                if (buffer.size < 11) break
                val bb = ByteBuffer.wrap(buffer).order(ByteOrder.BIG_ENDIAN)
                bb.get(); val length = bb.short.toInt() and 0xFFFF; bb.short; bb.short; bb.short
                val command = bb.short.toInt() and 0xFFFF
                if (length > 4096) { buffer = buffer.copyOfRange(1, buffer.size); continue }
                if (buffer.size < 11 + length) break
                out += command to buffer.copyOfRange(11, 11 + length)
                buffer = buffer.copyOfRange(11 + length, buffer.size)
            }
            return out
        }
    }
}

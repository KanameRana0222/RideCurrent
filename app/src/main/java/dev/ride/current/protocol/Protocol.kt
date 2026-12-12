package dev.ride.current.protocol

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

internal fun String.hex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
internal fun Byte.u() = toInt() and 255

internal object CurrentRegister {
    val range = 40..85
    val read get() = "5AA5013E0101A602".hex()
    fun write(amps: Int): ByteArray {
        require(amps in range)
        return "5AA5023E0102A6".hex() + byteArrayOf(amps.toByte(), 0)
    }

    fun parse(frame: ByteArray): Int? {
        if (frame.size !in 8..9 || frame[2].u() != frame.size - 7 ||
            !frame.copyOfRange(3, 7).contentEquals("013E04A6".hex())) return null
        return frame[7].u() + (if (frame.size == 9) frame[8].u() shl 8 else 0)
    }
}

/** One Enc2 session per GATT connection. The peer shares the packet counter. */
internal class Protocol(name: String) {
    val identity = name.toByteArray(Charsets.US_ASCII).copyOf(16)
    private val fixed = "97CFB802844143DE56002B3B34780A5D".hex()
    private val aes = Cipher.getInstance("AES/ECB/NoPadding")
    private var challenge = ByteArray(16)
    private var next = 2
    private var lastReceived = -1

    private fun key(a: ByteArray, b: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-1").digest(a.copyOf(16) + b)
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(digest.copyOf(16), "AES"))
    }

    private fun initial(body: ByteArray): ByteArray {
        key(identity, fixed)
        val mask = aes.doFinal(fixed)
        return ByteArray(body.size) { body[it] xor mask[it % 16] }
    }

    fun hello(): ByteArray {
        val body = "3E045B00".hex()
        val sum = body.sumOf { it.u() }.inv()
        return "5AA500".hex() + initial(body) + byteArrayOf(0, 0, sum.toByte(), (sum shr 8).toByte(), 0, 0)
    }

    fun identify(packet: ByteArray): ByteArray {
        require(packet.size >= 43)
        val body = initial(packet.copyOfRange(3, packet.size - 6))
        require(body.copyOf(3).contentEquals("043E5B".hex()))
        challenge = body.copyOfRange(4, 20)
        return body.copyOfRange(20, 34)
    }

    fun session(password: ByteArray) = key(password, challenge)

    private fun block(flag: Int, counter: Int, suffix: Int) =
        byteArrayOf(flag.toByte(), 0, 0, (counter shr 8).toByte(), counter.toByte()) +
            challenge.copyOf(8) + byteArrayOf(0, (suffix shr 8).toByte(), suffix.toByte())

    private fun transform(frame: ByteArray, counter: Int): ByteArray {
        val result = frame.copyOf()
        for (start in 3 until frame.size step 16) {
            val mask = aes.doFinal(block(1, counter, 1 + (start - 3) / 16))
            for (i in 0 until minOf(16, frame.size - start))
                result[start + i] = frame[start + i] xor mask[i]
        }
        return result
    }

    private fun tag(frame: ByteArray, counter: Int): ByteArray {
        var state = aes.doFinal(block(89, counter, frame.size - 3))
        fun absorb(start: Int, count: Int) {
            for (i in 0 until count) state[i] = state[i] xor frame[start + i]
            state = aes.doFinal(state)
        }
        absorb(0, 3)
        for (start in 3 until frame.size step 16) absorb(start, minOf(16, frame.size - start))
        val mask = aes.doFinal(block(1, counter, 0))
        return ByteArray(4) { state[it] xor mask[it] }
    }

    fun seal(frame: ByteArray): ByteArray {
        check(next <= 65535)
        val counter = next++
        return transform(frame, counter) + tag(frame, counter) +
            byteArrayOf((counter shr 8).toByte(), counter.toByte())
    }

    fun open(packet: ByteArray): ByteArray? {
        val end = packet.size - 6
        if (end < 7 || packet[2].u() != end - 7) return null
        val counter = packet[end + 4].u() * 256 + packet.last().u()
        if (counter <= lastReceived) return null
        val plain = transform(packet.copyOf(end), counter)
        if (!MessageDigest.isEqual(tag(plain, counter), packet.copyOfRange(end, end + 4))) return null
        lastReceived = counter
        next = maxOf(next, counter + 1)
        return plain
    }
}

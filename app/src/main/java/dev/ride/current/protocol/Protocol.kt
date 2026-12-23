package dev.ride.current.protocol

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

internal fun String.hex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
internal fun Byte.u() = toInt() and 255

internal object CurrentRegister {
    const val MODULE = Address.DASH
    const val INDEX = 0xA6
    private const val WIDTH = 2
    val range = 40..85
    val read get() = Frame.read(MODULE, INDEX, WIDTH)
    fun write(amps: Int): ByteArray {
        require(amps in range)
        return Frame.write(MODULE, INDEX, WIDTH, amps)
    }

    fun parse(frame: ByteArray) = Frame.value(frame, MODULE, INDEX, WIDTH, allowShort = true)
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
        val frame = Frame.handshake(Command.PRE_COMM)
        val body = frame.copyOfRange(Frame.PREFIX, frame.size)
        val sum = body.sumOf { it.u() }.inv()
        return frame.copyOf(Frame.PREFIX) + initial(body) +
            byteArrayOf(0, 0, sum.toByte(), (sum shr 8).toByte(), 0, 0)
    }

    fun identify(packet: ByteArray): ByteArray {
        val serialStart = Frame.HEADER + challenge.size
        val serialEnd = serialStart + 14
        require(packet.size >= serialEnd + Frame.TRAILER)
        val frame = packet.copyOf(Frame.PREFIX) +
            initial(packet.copyOfRange(Frame.PREFIX, packet.size - Frame.TRAILER))
        require(Frame.isReply(frame, Address.BLE, Command.PRE_COMM))
        challenge = frame.copyOfRange(Frame.HEADER, serialStart)
        return frame.copyOfRange(serialStart, serialEnd)
    }

    fun session(password: ByteArray) = key(password, challenge)

    private fun block(flag: Int, counter: Int, suffix: Int) =
        byteArrayOf(flag.toByte(), 0, 0, (counter shr 8).toByte(), counter.toByte()) +
            challenge.copyOf(8) + byteArrayOf(0, (suffix shr 8).toByte(), suffix.toByte())

    private fun transform(frame: ByteArray, counter: Int): ByteArray {
        val result = frame.copyOf()
        for (start in Frame.PREFIX until frame.size step 16) {
            val mask = aes.doFinal(block(1, counter, 1 + (start - Frame.PREFIX) / 16))
            for (i in 0 until minOf(16, frame.size - start))
                result[start + i] = frame[start + i] xor mask[i]
        }
        return result
    }

    private fun tag(frame: ByteArray, counter: Int): ByteArray {
        var state = aes.doFinal(block(89, counter, frame.size - Frame.PREFIX))
        fun absorb(start: Int, count: Int) {
            for (i in 0 until count) state[i] = state[i] xor frame[start + i]
            state = aes.doFinal(state)
        }
        absorb(0, Frame.PREFIX)
        for (start in Frame.PREFIX until frame.size step 16) absorb(start, minOf(16, frame.size - start))
        val mask = aes.doFinal(block(1, counter, 0))
        return ByteArray(Frame.TAG) { state[it] xor mask[it] }
    }

    fun seal(frame: ByteArray): ByteArray {
        check(next <= 65535)
        val counter = next++
        return transform(frame, counter) + tag(frame, counter) +
            byteArrayOf((counter shr 8).toByte(), counter.toByte())
    }

    fun open(packet: ByteArray): ByteArray? {
        val end = packet.size - Frame.TRAILER
        if (!Frame.validLength(packet, end)) return null
        val counter = packet[end + Frame.TAG].u() * 256 + packet.last().u()
        if (counter <= lastReceived) return null
        val plain = transform(packet.copyOf(end), counter)
        if (!MessageDigest.isEqual(tag(plain, counter), packet.copyOfRange(end, end + Frame.TAG))) return null
        lastReceived = counter
        next = maxOf(next, counter + 1)
        return plain
    }
}

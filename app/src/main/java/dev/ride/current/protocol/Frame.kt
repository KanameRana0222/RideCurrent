package dev.ride.current.protocol

// 根据 NinebotCrypto (Enc2) 与 BFG 校准逻辑逆向整理；模块名按寄存器用途标注。
internal object Address {
    const val CLIENT = 0x3E
    const val BLE = 0x04
    const val DASH = 0x01
    const val METER = 0x10
    const val CENTER = 0x09
}

internal object Command {
    const val READ = 0x01
    const val WRITE = 0x02
    const val READ_REPLY = 0x04
    const val PRE_COMM = 0x5B
    const val SET_PASSWORD = 0x5C
    const val AUTH = 0x5D
}

/** 5A A5 LEN | SRC DST CMD INDEX | DATA[LEN]；握手应答的 INDEX 表示状态。 */
internal object Frame {
    private val magic = "5AA5".hex()
    const val PREFIX = 3
    const val HEADER = PREFIX + 4
    const val TAG = 4
    const val TRAILER = TAG + 2
    const val PENDING = 0
    const val SUCCESS = 1

    fun packetSize(buffer: ByteArray): Int {
        check(buffer[0] == magic[0] && buffer[1] == magic[1]) { "无效的车辆数据帧" }
        return HEADER + buffer[2].u() + TRAILER
    }

    fun validLength(bytes: ByteArray, end: Int) = end >= HEADER && bytes[2].u() == end - HEADER

    private fun request(module: Int, command: Int, index: Int, data: ByteArray): ByteArray {
        require(data.size <= 255)
        return magic + byteArrayOf(data.size.toByte(), Address.CLIENT.toByte(), module.toByte(),
            command.toByte(), index.toByte()) + data
    }

    fun handshake(command: Int, data: ByteArray = byteArrayOf()) =
        request(Address.BLE, command, 0, data)

    fun read(module: Int, index: Int, width: Int) =
        request(module, Command.READ, index, byteArrayOf(width.toByte()))

    // 当前可写值均为单字节；双字节寄存器的高字节固定为零。
    fun write(module: Int, index: Int, width: Int, value: Int) =
        request(module, Command.WRITE, index, byteArrayOf(value.toByte()).copyOf(width))

    fun isReply(frame: ByteArray, module: Int, command: Int) =
        frame.size >= HEADER && frame[3].u() == module &&
            frame[4].u() == Address.CLIENT && frame[5].u() == command

    fun status(frame: ByteArray) = frame[6].u()

    // 普通字段只读取指定宽度；电流和扩展读取接受较短应答，但不接受超长应答。
    fun value(frame: ByteArray, module: Int, index: Int, width: Int, allowShort: Boolean = false): Int? {
        if (!isReply(frame, module, Command.READ_REPLY) || frame[6].u() != index) return null
        val size = frame.size - HEADER
        if (allowShort) {
            if (size !in 1..width || !validLength(frame, frame.size)) return null
        } else if (size < width) return null
        return frame[HEADER].u() + if (width == 2 && size >= 2) frame[HEADER + 1].u() shl 8 else 0
    }
}

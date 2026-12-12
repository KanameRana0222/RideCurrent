package dev.ride.current.session

import dev.ride.current.protocol.*
import java.security.SecureRandom

internal interface Transport {
    interface Listener {
        fun connected()
        fun received(chunk: ByteArray)
        fun sent()
        fun failed(reason: String)
    }
    fun connect(listener: Listener)
    fun send(packet: ByteArray)
    fun close()
}

internal interface Timer {
    fun schedule(delay: Long, action: () -> Unit)
    fun clear()
}

internal class VehicleSession(
    val name: String,
    key: ByteArray?,
    private val link: Transport,
    private val timer: Timer,
    private val update: (String) -> Unit,
    private val disconnected: (String) -> Unit
) : Transport.Listener {
    private enum class Step { CONNECT, HELLO, PREPARE, CONFIRM, AUTH, READY, READ, WRITE }
    private val protocol = Protocol(name)
    private val manual = key != null
    private val secret = key?.clone() ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
    private lateinit var serial: ByteArray
    private var step = Step.CONNECT
    private var closed = false
    private var expected: Int? = null
    private var buffer = byteArrayOf()
    private var amps: Int? = null
    val reading get() = amps
    val ready get() = step == Step.READY && !closed

    private fun timeout() {
        when (step) {
            Step.READ -> {
                amps = null
                step = Step.READY
                update(if (expected == null) "读取超时，请重试" else "未能核对写入结果，请重新读取")
                expected = null
            }
            Step.CONFIRM -> close("车端确认超时")
            Step.AUTH -> close("认证超时，请检查密钥或重新配对")
            else -> close("通信超时，请重新连接")
        }
    }

    private fun waitFor(next: Step, message: String, millis: Long = 6000) {
        step = next
        timer.clear()
        timer.schedule(millis, ::timeout)
        update(message)
    }

    fun connect() = guarded {
        waitFor(Step.CONNECT, "正在连接车辆…", 15000)
        link.connect(this)
    }

    fun close(message: String = "已断开连接") {
        if (closed) return
        closed = true
        timer.clear()
        secret.fill(0)
        link.close()
        disconnected(message)
    }

    private fun guarded(action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (_: SecurityException) {
            close("请授予蓝牙权限")
        } catch (e: Exception) {
            close(e.message ?: "蓝牙通信失败")
        }
    }

    override fun failed(reason: String) = close(reason)

    override fun connected() = guarded {
        waitFor(Step.HELLO, "正在核对序列号…")
        send(protocol.hello())
    }

    private fun send(packet: ByteArray) = link.send(packet)

    override fun sent() {
        if (step == Step.WRITE && !closed) timer.schedule(450) {
            if (step == Step.WRITE) guarded { requestReading() }
        }
    }

    override fun received(chunk: ByteArray) = guarded {
        buffer += chunk
        while (!closed && buffer.size >= 3) {
            check(buffer[0].u() == 90 && buffer[1].u() == 165) { "无效的车辆数据帧" }
            val size = 13 + buffer[2].u()
            if (buffer.size < size) break
            val packet = buffer.copyOf(size)
            buffer = buffer.copyOfRange(size, buffer.size)
            receive(packet)
        }
    }

    private fun authFrame() = "5AA50E3E045D00".hex() + serial

    private fun authenticate() {
        protocol.session(secret)
        waitFor(Step.AUTH, "正在认证…")
        send(protocol.seal(authFrame()))
    }

    private fun prepare(index: Int) {
        if (index == 3) {
            protocol.session(protocol.identity)
            waitFor(Step.CONFIRM, "请在 60 秒内按下车辆配对键", 60000)
            send(protocol.seal("5AA5203E045C00".hex() + secret))
        } else {
            send(protocol.seal(authFrame()))
            timer.schedule(510) { guarded { prepare(index + 1) } }
        }
    }

    private fun receive(packet: ByteArray) {
        if (step == Step.HELLO) {
            serial = protocol.identify(packet)
            check(String(serial, Charsets.US_ASCII).equals(name, true)) { "序列号与所选车辆不符" }
            if (manual) authenticate() else {
                protocol.session(secret)
                waitFor(Step.PREPARE, "正在准备配对…")
                prepare(0)
            }
            return
        }
        if (step == Step.PREPARE || step == Step.CONNECT) return
        var plain = protocol.open(packet)
        if (plain == null && step == Step.CONFIRM) {
            protocol.session(secret)
            plain = protocol.open(packet)
            if (plain == null) protocol.session(protocol.identity)
        }
        if (plain == null || plain[4].u() != 62) return
        val command = plain[5].u()
        when (step) {
            Step.CONFIRM -> if (plain[3].u() == 4 && command == 92 && plain.size == 7) {
                when (plain[6].u()) {
                    0 -> return
                    1 -> authenticate()
                    else -> close("车辆拒绝配对")
                }
            }
            Step.AUTH -> if (plain[3].u() == 4 && command == 93) {
                check(plain[6].u() == 1) { "认证失败，请检查密钥" }
                secret.fill(0)
                requestReading()
            }
            Step.READ -> {
                val result = CurrentRegister.parse(plain) ?: return
                timer.clear()
                amps = result
                step = Step.READY
                val target = expected
                expected = null
                update(when {
                    target == null -> "已读取控制器设置"
                    target == result -> "已写入并核对 $result A"
                    else -> "写入未确认，实际读数为 $result A"
                })
            }
            else -> Unit
        }
    }

    private fun requestReading() {
        waitFor(Step.READ, if (expected == null) "正在读取电流上限…" else "正在核对写入结果…")
        send(protocol.seal(CurrentRegister.read))
    }

    fun refresh() = guarded { if (ready) requestReading() }

    fun applyCurrent(target: Int) = guarded {
        if (ready && amps != null && target != amps && target in CurrentRegister.range) {
            expected = target
            waitFor(Step.WRITE, "正在写入 $target A…")
            send(protocol.seal(CurrentRegister.write(target)))
        }
    }
}

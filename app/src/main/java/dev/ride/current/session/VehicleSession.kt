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
    private val disconnected: (String) -> Unit,
    private val backup: ((VehicleInfo, (Boolean) -> Unit) -> Unit)? = null
) : Transport.Listener {
    private enum class Step { CONNECT, HELLO, PREPARE, CONFIRM, AUTH, READY, READ, WRITE,
        INFO, BACKUP, CALIBRATE, VERIFY, DELAY, DIAGNOSTIC }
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
    var info = VehicleInfo(emptyMap())
        private set
    private var pending: Calibration? = null
    private var written = false
    private var attempts = 0
    private val queue = ArrayDeque<Field>()
    private val values = mutableMapOf<Field, Int>()
    private val samples = mutableMapOf<Field, MutableList<Int>>()
    private var scanning = false
    private var diagnostic: DiagnosticScan? = null
    val diagnosing get() = step == Step.DIAGNOSTIC && !closed
    var diagnosticReport: DiagnosticReport? = null
        private set

    private fun timeout() {
        when (step) {
            Step.READ -> {
                amps = null
                if (expected == null && backup != null) return guarded { readInfo() }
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
        disconnected(if (written) "$message，写入结果未确认，请重新连接读取" else message)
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
        if (step == Step.CALIBRATE && !closed) {
            delay(if (pending?.field == Field.DIS) 2200 else 2400, ::verify)
        }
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
                if (expected == null && backup != null) return readInfo()
                step = Step.READY
                val target = expected
                expected = null
                update(when {
                    target == null -> "已读取控制器设置"
                    target == result -> "已写入并核对 $result A"
                    else -> "写入未确认，实际读数为 $result A"
                })
            }
            Step.INFO -> queue.first().parse(plain)?.let { accept(it) }
            Step.DIAGNOSTIC -> diagnosticReply(plain)
            Step.VERIFY -> pending?.field?.parse(plain)?.let { checked(it) }
            else -> Unit
        }
    }

    private fun requestReading() {
        waitFor(Step.READ, if (expected == null) "正在读取电流上限…" else "正在核对写入结果…")
        send(protocol.seal(CurrentRegister.read))
    }

    fun refresh() = guarded { if (ready) requestReading() }

    fun startDiagnostic() = guarded {
        if (!ready) return@guarded
        diagnostic = DiagnosticScan()
        diagnosticReport = null
        step = Step.DIAGNOSTIC
        nextDiagnostic()
    }

    private fun nextDiagnostic() {
        val scan = checkNotNull(diagnostic)
        update("扩展读取 · ${scan.progress}")
        timer.schedule(650) { guarded { diagnosticReply(null) } }
        send(protocol.seal(scan.request()))
    }

    private fun diagnosticReply(frame: ByteArray?) {
        val scan = checkNotNull(diagnostic)
        if (!scan.accept(frame)) return
        timer.clear()
        if (scan.complete) finishDiagnostic("扩展读取完成")
        else nextDiagnostic()
    }

    fun stopDiagnostic() {
        if (diagnosing) finishDiagnostic("扩展读取已停止")
    }

    private fun finishDiagnostic(message: String) {
        val scan = checkNotNull(diagnostic)
        diagnosticReport = scan.snapshot(name, info)
        diagnostic = null
        finish("$message · ${scan.progress}")
    }

    fun calibrate(change: Calibration) = guarded {
        if (!ready || backup == null || !change.allowed(name, info)) return@guarded
        pending = change
        readInfo()
    }

    private fun readInfo() {
        values.clear()
        samples.clear()
        scanning = false
        queue.clear()
        queue.addAll(Field.basic)
        next()
    }

    private fun next() {
        timer.clear()
        if (queue.isEmpty() && !scanning && VehicleInfo(values).needsScan) {
            scanning = true
            Field.scan.forEach { field -> repeat(3) { queue.add(field) } }
        }
        if (queue.isEmpty()) {
            val stable = samples.mapNotNull { (field, list) ->
                list.firstOrNull { n -> list.count { it == n } >= 2 }?.let { field to it }
            }.toMap()
            return complete(VehicleInfo(values.toMap(), stable))
        }
        step = Step.INFO
        val field = queue.first()
        val phase = when {
            written -> "写后核对"
            pending != null -> "写前核对"
            scanning -> "容量兼容扫描"
            else -> "正在读取"
        }
        update("$phase · ${field.label}…")
        timer.schedule(if (scanning) 650 else 3000) { guarded { accept(null) } }
        send(protocol.seal(field.request()))
    }

    private fun accept(value: Int?) {
        val field = queue.removeFirst()
        if (value != null) {
            if (scanning) samples.getOrPut(field) { mutableListOf() }.add(value)
            else values[field] = value
        }
        next()
    }

    private fun finish(message: String) {
        timer.clear()
        pending = null
        written = false
        step = Step.READY
        update(message)
    }

    private fun complete(fresh: VehicleInfo) {
        val old = info
        info = fresh
        val change = pending ?: return finish("车辆信息已读取 · 仪表 ${values.size}/${Field.basic.size}" +
            if (amps == null) " · 电流未读到" else "")
        if (written) {
            return finish(when {
                info[change.field] != change.target -> "写入未确认，请重新读取"
                change.field == Field.DIS -> "仪表电压已回读核对，断电保持仍需验证"
                info[Field.CORE] != info.expected -> "计量档位已核对，容量尚未匹配"
                else -> "计量档位和容量已核对"
            })
        }
        if (!old.sameConfig(info) || !change.allowed(name, info)) return finish("配置发生变化或读取不完整，请重新确认")
        waitFor(Step.BACKUP, "正在保存原始配置…")
        checkNotNull(backup)(info) { ok ->
            guarded {
                if (step != Step.BACKUP) return@guarded
                if (!ok) return@guarded finish("备份失败，未写入")
                attempts = 0
                written = true
                waitFor(Step.CALIBRATE, "正在写入${change.field.label}…")
                send(protocol.seal(change.packet()))
            }
        }
    }

    private fun delay(ms: Long, action: () -> Unit) {
        timer.clear()
        step = Step.DELAY
        update("等待车辆更新，准备回读…")
        timer.schedule(ms) { guarded(action) }
    }

    private fun verify() {
        step = Step.VERIFY
        attempts++
        timer.schedule(4500) { guarded { checked(null) } }
        send(protocol.seal(checkNotNull(pending).field.request()))
    }

    private fun checked(raw: Int?) {
        timer.clear()
        when {
            raw == pending?.target -> delay(3000, ::readInfo)
            attempts < 3 -> delay(1000, ::verify)
            else -> {
                info = VehicleInfo(emptyMap())
                finish("写入未确认，请重新读取车辆信息")
            }
        }
    }

    fun applyCurrent(target: Int) = guarded {
        if (ready && amps != null && target != amps && target in CurrentRegister.range) {
            expected = target
            waitFor(Step.WRITE, "正在写入 $target A…")
            send(protocol.seal(CurrentRegister.write(target)))
        }
    }
}

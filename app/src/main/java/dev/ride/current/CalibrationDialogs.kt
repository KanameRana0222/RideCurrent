package dev.ride.current

import android.os.CountDownTimer
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.ride.current.protocol.Calibration
import dev.ride.current.protocol.Field
import dev.ride.current.protocol.Field.*

private fun Int?.hexValue() = this?.let { "0x%02X".format(it) } ?: "—"

internal fun ControllerState.summary(): String {
    fun unit(f: Field, suffix: String) = info[f]?.let { "$it $suffix" } ?: "—"
    fun soc(f: Field) = info[f]?.takeIf { it in 0..100 }?.let { "$it%" } ?: "—"
    fun version(f: Field) = info[f]?.let { "${it shr 8 and 15}.${it shr 4 and 15}.${it and 15}" } ?: "—"
    val dis = DIS.voltage(info[DIS])
    val nominal = dis ?: info.estimatedVoltage
    val meter = PROFILE.voltage(info[PROFILE])
    return buildString {
        appendLine("仪表电量  ${soc(BATTERY)}　计量电量  ${soc(SOC)}")
        appendLine("铅酸电压  ${info[VOLTS]?.let { "${it / 100.0} V" } ?: "—"}")
        appendLine("仪表档位  ${nominal?.let { "$it V" } ?: "—"}${if (dis == null && nominal != null) "（推算）" else ""}")
        appendLine("计量档位  ${PROFILE.describe(info[PROFILE])}")
        if (nominal != null && meter != null && nominal != meter) appendLine("注意：仪表与计量电压档不一致")
        appendLine("计量容量  ${unit(CORE, "mAh")}")
        info.compatibleCapacity?.let { appendLine("兼容扫描  $it mAh") }
        appendLine("剩余容量  ${unit(REMAIN, "mAh")} · ${unit(ENERGY, "Wh")}")
        appendLine("电流上限  ${reading ?: "—"} A")
        appendLine()
        appendLine("仪表  ${version(DASH)}　计量  ${version(METER)}")
        appendLine("彩屏  ${version(COLOR)}　中控  ${version(CENTER)}")
        append("计量通信  ${info.mode ?: if (ready) "不支持写入" else "—"}")
    }
}

internal fun ControllerState.detail(f: Field) = buildString {
    append("${f.label}　${f.describe(info[f])}")
    originals[f]?.let { append("\n首次备份　${f.describe(it)}") }
    if (ready && name != null) info.blocked(name, f)?.let { append("\n只读：$it") }
}

internal fun ControllerState.canEdit(f: Field) = ready && name != null && info.blocked(name, f) == null
internal fun ControllerState.restorable() = originals.map { Calibration(it.key, it.value) }
    .filter { ready && name != null && it.allowed(name, info) }

internal class CalibrationDialogs(private val activity: MainActivity, private val model: ControllerViewModel) {
    private fun dialog(title: String) = MaterialAlertDialogBuilder(activity).setTitle(title)
        .setNegativeButton("取消", null)

    fun diagnose() {
        val s = model.current
        val text = buildString {
            appendLine("模块 / 寄存器　原始值")
            appendLine("电流上限  01/A6　${s.reading.hexValue()}")
            Field.basic.forEach { f ->
                appendLine("${f.label}  %02X/%02X　${s.info[f].hexValue()}".format(f.module, f.index))
            }
            if (s.info.needsScan) {
                appendLine("\n容量扫描 · 三次中至少两次一致")
                Field.scan.forEach { appendLine("${it.index.hexValue()}　${s.info.scanned[it].hexValue()}") }
            }
            appendLine("\n${s.detail(DIS)}")
            append(s.detail(PROFILE))
        }
        val dialog = MaterialAlertDialogBuilder(activity).setTitle("只读诊断").setMessage(text)
            .setPositiveButton("关闭", null)
            .setNeutralButton("扩展读取") { _, _ ->
                dialog("扩展只读诊断")
                    .setMessage("将逐项读取仪表和计量模块各 256 个地址及中控版本，可能需要约 6 分钟。请停稳车辆并保持应用在前台。可随时停止，断开连接后结果清除。继续会覆盖上次结果。")
                    .setPositiveButton("开始读取") { _, _ -> model.startDiagnostic(s) }.show()
            }
        model.diagnosticReport?.let { report ->
            dialog.setNegativeButton("查看结果") { _, _ ->
                MaterialAlertDialogBuilder(activity).setTitle("扩展读取结果")
                    .setMessage("仅保留 SN 前四位。未知寄存器可能含车辆标识，请勿直接公开。\n${report.text(BuildConfig.VERSION_NAME)}")
                    .setNeutralButton("导出") { _, _ -> activity.reports.choose(report, share = false) }
                    .setNegativeButton("分享") { _, _ -> activity.reports.choose(report, share = true) }
                    .setPositiveButton("关闭", null).show()
                    .findViewById<android.widget.TextView>(android.R.id.message)?.setTextIsSelectable(true)
            }
        }
        dialog.show()
    }

    fun choose(f: Field) {
        val s = model.current
        if (!s.canEdit(f)) return
        val old = s.info[f] ?: return
        val voltages = Field.voltages.indices.filter { f != DIS || Field.voltages[it] != f.voltage(old) }
        dialog("选择${f.label}").setItems(voltages.map { "${Field.voltages[it]} V" }.toTypedArray()) { _, i ->
            val code = voltages[i]
            if (f == DIS) confirm(s, Calibration(f, (old and 0xF0) or (code + 1)))
            else {
                val targets = (0..15).map { (it shl 4) or code }.filter { it != old }
                dialog("选择容量档").setItems(targets.map(f::describe).toTypedArray()) { _, j ->
                    confirm(s, Calibration(f, targets[j]))
                }.show()
            }
        }.show()
    }

    fun restore() {
        val s = model.current
        val changes = s.restorable()
        val choices = changes.map { "${it.field.label} · ${it.field.describe(it.target)}" }
        dialog("恢复首次备份").setItems(choices.toTypedArray()) { _, i -> confirm(s, changes[i]) }.show()
    }

    private fun confirm(s: ControllerState, change: Calibration) {
        if (model.current !== s) return
        val (field, target) = change
        val old = s.info[field] ?: return
        val persistent = field == DIS
        val observed = setOf(0xC1, 0xC2, 0x51, 0x52, 0x53)
        val extra = persistent && (old !in observed || target !in observed)
        val summary = "${s.name} · ${field.label}\n${field.describe(old)} → ${field.describe(target)}\n" +
            "${old.hexValue()} → ${target.hexValue()}"
        val risk = if (persistent) "持久配置可能在断电后保留。旧车型上曾出现计量模块损坏、车辆无法启动的情况。"
            else "计量档位断电后可能恢复。档位与电池不符会导致电量和续航显示异常。"
        val check = CheckBox(activity).apply { text = if (extra) "我确认使用未验证编码并了解风险" else "我已核对电池规格并了解风险" }
        val alert = dialog("确认校准").setMessage("$summary\n\n$risk\n写前将自动备份原值。")
            .setView(check).setPositiveButton(if (persistent) "继续" else "写入") { _, _ ->
                if (persistent) dialog(if (extra) "含未验证编码，仍要写入？" else "写入仪表持久配置？")
                    .setMessage(summary).setPositiveButton("写入") { _, _ -> model.calibrate(s, change) }.show()
                else model.calibrate(s, change)
            }.show()
        val button = alert.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = false
        val countdown = object : CountDownTimer(if (persistent) 30000L else 3000L, 1000) {
            override fun onTick(ms: Long) { button.text = activity.getString(R.string.seconds, (ms + 999) / 1000) }
            override fun onFinish() {
                button.text = if (persistent) "继续" else "写入"
                button.isEnabled = check.isChecked
                check.setOnCheckedChangeListener { _, checked -> button.isEnabled = checked }
            }
        }
        alert.setOnDismissListener { countdown.cancel() }
        countdown.start()
    }
}

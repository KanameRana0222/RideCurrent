package dev.ride.current.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonObject

internal data class DiagnosticRow(val address: String, val raw: String?, val label: String)

internal class DiagnosticReport(
    private val snPrefix: String?,
    private val firmware: Map<String, String?>,
    private val total: Int,
    private val rows: List<DiagnosticRow>
) {
    private val hits = rows.count { it.raw != null }
    private val timeouts = rows.size - hits
    private val complete = rows.size == total

    fun text(version: String) = buildString {
        appendLine("RideCurrent $version · SN 前缀 ${snPrefix ?: "未知"}")
        appendLine(if (complete) "完整扫描" else "部分扫描")
        appendLine("${rows.size}/$total · 已读取 $hits · 超时 $timeouts")
        appendLine("基础读取 · 固件原始版本")
        firmware.forEach { (label, value) -> appendLine("$label  ${value ?: "—"}") }
        appendLine("扩展读取 · 模块/寄存器  原始值（小端解析）")
        rows.forEach { appendLine("${it.address}  ${it.raw ?: "超时"}  ${it.label}".trimEnd()) }
    }

    fun json(version: String) = JsonObject().apply {
        addProperty("appVersion", version)
        addProperty("snPrefix", snPrefix)
        addProperty("complete", complete)
        addProperty("total", total)
        addProperty("processed", rows.size)
        addProperty("received", hits)
        addProperty("timeouts", timeouts)
        add("baselineFirmware", JsonObject().apply {
            firmware.forEach { (label, value) -> addProperty(label, value) }
        })
        add("registers", JsonArray().apply {
            rows.forEach { row ->
                add(JsonObject().apply {
                    addProperty("address", row.address)
                    addProperty("label", row.label)
                    addProperty("status", if (row.raw == null) "timeout" else "ok")
                    addProperty("raw", row.raw)
                })
            }
        })
    }.toString()
}

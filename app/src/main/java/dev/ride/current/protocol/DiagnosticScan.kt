package dev.ride.current.protocol

/** Independent of VehicleInfo: exploratory reads must never authorize a write. */
internal class DiagnosticScan {
    private data class Register(val module: Int, val index: Int) {
        val field = Field.entries.firstOrNull { it.module == module && it.index == index }
        val width = field?.width ?: 2
        val address = "%02X/%02X".format(module, index)
    }

    private val registers = buildList {
        add(Register(Field.CENTER.module, Field.CENTER.index))
        for (module in listOf(0x01, 0x10)) {
            for (index in 0..255) add(Register(module, index))
        }
    }
    private val rows = mutableListOf<DiagnosticRow>()
    private var hits = 0
    private val current get() = registers[rows.size]
    val complete get() = rows.size == registers.size
    val progress get() = "${rows.size}/${registers.size} · 已读取 $hits · 超时 ${rows.size - hits}"

    fun request() = with(current) {
        byteArrayOf(90, -91, 1, 62, module.toByte(), 1, index.toByte(), width.toByte())
    }

    fun accept(frame: ByteArray?): Boolean = with(current) {
        val value = if (frame == null) null else {
            if (frame.size !in 8..(7 + width) || frame[2].u() != frame.size - 7 ||
                frame[3].u() != module || frame[4].u() != 62 || frame[5].u() != 4 ||
                frame[6].u() != index) return false
            hits++
            if (frame.size == 8) "0x%02X".format(frame[7].u())
            else "0x%02X%02X".format(frame[8].u(), frame[7].u())
        }
        val label = if (module == 1 && index == 0xA6) "电流上限" else field?.label.orEmpty()
        rows.add(DiagnosticRow(address, value, label))
        true
    }

    fun snapshot(name: String, info: VehicleInfo) = DiagnosticReport(
        name.take(4).takeIf { it.matches(Regex("[A-Za-z0-9]{4}")) },
        listOf(Field.DASH, Field.METER, Field.COLOR, Field.CENTER).associate { field ->
            field.label to info[field]?.let { "0x%04X".format(it) }
        },
        registers.size, rows.toList()
    )
}

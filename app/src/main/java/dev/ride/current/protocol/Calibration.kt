package dev.ride.current.protocol

import kotlin.math.abs

internal enum class Field(val label: String, val index: Int, val module: Int = 1, val width: Int = 2) {
    PROFILE("计量档位", 0, 16, 1), SOC("计量电量", 2, 16, 1), CORE("容量", 28, 16),
    DASH("仪表版本", 0x1A), ENERGY("剩余能量", 0x1E), REMAIN("剩余容量", 0x44),
    BATTERY("仪表电量", 0xB5), VOLTS("铅酸电压", 0xB1), METER("计量版本", 0x3D),
    COLOR("彩屏版本", 0xD1), CENTER("中控版本", 2, 9), DIS("仪表电压", 0x92),
    C0E("容量候选", 14, 16), C0F("容量候选", 15, 16),
    C1A("容量候选", 26, 16), C1E("容量候选", 30, 16);

    fun request() = "5AA5013E".hex() + byteArrayOf(module.toByte(), 1, index.toByte(), width.toByte())

    fun parse(p: ByteArray): Int? {
        if (p.size < 7 + width || p[3].u() != module || p[4].u() != 62 ||
            p[5].u() != 4 || p[6].u() != index) return null
        return p[7].u() + if (width == 2) p[8].u() shl 8 else 0
    }

    fun voltage(raw: Int?): Int? {
        if (raw == null || raw !in 0..255 || this !in listOf(DIS, PROFILE)) return null
        return voltages.getOrNull((raw and 15) - if (this == DIS) 1 else 0)
    }

    fun describe(raw: Int?): String {
        val v = voltage(raw) ?: return "未知"
        return if (this == DIS) "$v V" else "$v V · ${capacity(raw)} mAh · 档 ${raw!! shr 4}"
    }

    companion object {
        val voltages = listOf(72, 60, 48)
        val basic = entries.take(DIS.ordinal + 1)
        val scan = listOf(C0E, C0F, C1A, CORE, C1E)
        private val capacities = listOf(20000,10500,18000,36000,10500,26000,14000,38000,
            13000,22000,39000,45000,46000,55000,52000,18000)

        fun capacity(profile: Int?): Int? = when {
            PROFILE.voltage(profile) == null -> null
            profile == 0x52 -> 24500
            else -> capacities[profile!! shr 4]
        }
    }
}

internal data class VehicleInfo(val values: Map<Field, Int>, val scanned: Map<Field, Int> = emptyMap()) {
    operator fun get(f: Field) = values[f]
    val expected = Field.capacity(this[Field.PROFILE])
    val needsScan = expected != null && (this[Field.METER] !in listOf(0x286, 0x429) || this[Field.CORE] != expected)
    val compatibleCapacity: Int? = run {
        val (a,b,c,d,e) = Field.scan.map { scanned[it]?.takeIf { n -> n in 5000..100000 } }
        when {
            a != null && a == b -> a
            expected in listOf(a,b,d) -> expected
            d != null && (d == a || d == b) -> d
            c != null && c == e -> c
            else -> a ?: b ?: d
        }
    }
    val mode = when {
        expected == null -> null
        this[Field.SOC] in 0..100 && this[Field.CORE] == expected -> "标准"
        compatibleCapacity != null && (this[Field.SOC] in 0..100 || this[Field.BATTERY] in 0..100) -> "容量兼容"
        else -> null
    }
    val estimatedVoltage: Int? get() {
        val remaining = this[Field.REMAIN]?.takeIf { it >= 500 } ?: return null
        val v = (this[Field.ENERGY] ?: return null) * 1000.0 / remaining
        return Field.voltages.firstOrNull { abs(v - it) <= 4.5 }
    }

    fun blocked(name: String, field: Field): String? = when {
        name.startsWith("N", true) -> "此序列号仅支持读取仪表和计量模块"
        field.voltage(this[field]) == null -> "${field.label}未读到或无法识别"
        mode == null -> "计量档位、电量或容量未通过校验"
        field == Field.DIS && (this[Field.DASH] != 0x259 || this[Field.COLOR] != 0x155 ||
            this[Field.CENTER] != 0x5CA || this[Field.METER] != 0x429) -> "四项固件版本未匹配已验证组合"
        else -> null
    }

    fun sameConfig(other: VehicleInfo) = listOf(Field.DIS, Field.PROFILE, Field.CORE, Field.METER,
        Field.CENTER, Field.COLOR, Field.DASH).all { this[it] == other[it] } &&
        mode == other.mode && compatibleCapacity == other.compatibleCapacity
}

internal data class Calibration(val field: Field, val target: Int) {
    fun allowed(name: String, info: VehicleInfo): Boolean {
        val old = info[field] ?: return false
        return info.blocked(name, field) == null && field.voltage(target) != null && old != target &&
            (field == Field.PROFILE || old shr 4 == target shr 4)
    }

    fun packet() = when (field) {
        Field.DIS -> "5AA5023E010292".hex() + byteArrayOf(target.toByte(), 0)
        Field.PROFILE -> "5AA5013E100200".hex() + target.toByte()
        else -> error("只读字段")
    }
}

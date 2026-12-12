package dev.ride.current.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.*

internal data class Candidate(val name: String, val device: BluetoothDevice)

@SuppressLint("MissingPermission")
internal class VehicleScanner(
    private val scanner: BluetoothLeScanner,
    private val found: (Candidate) -> Unit,
    private val finished: (String?) -> Unit
) : ScanCallback() {
    private val timer = MainTimer()
    private val seen = mutableSetOf<String>()
    private var running = false

    fun start() {
        running = true
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, this)
            timer.schedule(12000) {
                stop()
                finished(null)
            }
        } catch (_: Exception) {
            stop()
            finished("无法扫描，请检查蓝牙和权限")
        }
    }

    override fun onScanResult(callbackType: Int, result: ScanResult) {
        if (!running) return
        try {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (name.length == 14 && seen.add(result.device.address)) found(Candidate(name, result.device))
        } catch (_: SecurityException) {
            stop()
            finished("请重新授予蓝牙权限")
        }
    }

    override fun onScanFailed(errorCode: Int) {
        if (!running) return
        stop()
        finished("蓝牙扫描失败 ($errorCode)，请稍后重试")
    }

    fun stop() {
        if (!running) return
        running = false
        timer.clear()
        runCatching { scanner.stopScan(this) }
    }
}

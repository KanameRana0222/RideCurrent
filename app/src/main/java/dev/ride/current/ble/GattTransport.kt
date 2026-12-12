@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package dev.ride.current.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.ride.current.session.Timer
import dev.ride.current.session.Transport
import java.util.UUID

internal class MainTimer : Timer {
    private val handler = Handler(Looper.getMainLooper())
    override fun schedule(delay: Long, action: () -> Unit) {
        handler.postDelayed(action, delay)
    }
    override fun clear() = handler.removeCallbacksAndMessages(null)
}

@SuppressLint("MissingPermission")
internal class GattTransport(
    private val context: Context,
    private val device: BluetoothDevice
) : BluetoothGattCallback(), Transport {
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private lateinit var listener: Transport.Listener
    private lateinit var tx: BluetoothGattCharacteristic
    private val queue = ArrayDeque<ByteArray>()
    private fun uart(n: Int) = UUID.fromString("6e40000$n-b5a3-f393-e0a9-e50e24dcca9e")

    override fun connect(listener: Transport.Listener) {
        this.listener = listener
        gatt = checkNotNull(device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE))
    }

    override fun close() {
        val old = gatt
        gatt = null
        queue.clear()
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
    }

    private fun event(g: BluetoothGatt, action: () -> Unit) {
        main.post {
            if (gatt === g) {
                try {
                    action()
                } catch (e: Exception) {
                    listener.failed(e.message ?: "蓝牙通信失败")
                }
            }
        }
    }

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) = event(g) {
        when {
            status != 0 || state == BluetoothProfile.STATE_DISCONNECTED -> listener.failed("连接已断开 ($status)")
            state == BluetoothProfile.STATE_CONNECTED -> check(g.requestMtu(512)) { "协商数据长度失败" }
        }
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = event(g) {
        check(status == 0 && mtu >= 48 && g.discoverServices()) { "蓝牙数据长度或服务不兼容" }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = event(g) {
        val service = g.getService(uart(1))
        check(status == 0 && service != null) { "未找到车辆服务" }
        tx = checkNotNull(service.getCharacteristic(uart(2))) { "缺少发送通道" }
        val rx = checkNotNull(service.getCharacteristic(uart(3))) { "缺少通知通道" }
        val cccd = checkNotNull(rx.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")))
        check(g.setCharacteristicNotification(rx, true)) { "无法开启车辆通知" }
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS else {
            cccd.value = value
            g.writeDescriptor(cccd)
        }
        check(ok) { "订阅通知失败" }
    }

    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = event(g) {
        check(status == 0) { "车辆通知不可用" }
        listener.connected()
    }

    override fun send(packet: ByteArray) {
        queue.addLast(packet)
        if (queue.size == 1) writeNext()
    }

    private fun writeNext() {
        val g = checkNotNull(gatt)
        val packet = queue.first()
        val type = if (tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val ok = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(tx, packet, type) == BluetoothStatusCodes.SUCCESS else {
            tx.writeType = type
            tx.value = packet
            g.writeCharacteristic(tx)
        }
        check(ok) { "发送失败，请重新连接" }
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = event(g) {
        check(status == 0) { "蓝牙发送失败 ($status)" }
        queue.removeFirst()
        if (queue.isEmpty()) listener.sent() else writeNext()
    }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
        event(g) { if (c.uuid == uart(3)) listener.received(value) }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        c.value?.clone()?.let { onCharacteristicChanged(g, c, it) }
    }
}

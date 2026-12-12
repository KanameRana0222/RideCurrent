package dev.ride.current

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import dev.ride.current.ble.Candidate
import dev.ride.current.ble.GattTransport
import dev.ride.current.ble.MainTimer
import dev.ride.current.protocol.CurrentRegister
import dev.ride.current.protocol.hex
import dev.ride.current.session.VehicleSession

internal data class ControllerState(
    val message: String = "扫描附近的车辆，选择序列号进行配对",
    val name: String? = null,
    val manual: Boolean = false,
    val ready: Boolean = false,
    val reading: Int? = null,
    val target: Int? = null
) {
    val editable get() = ready && reading != null
    val canWrite get() = editable && target != null && target != reading
}

internal class ControllerViewModel(app: Application) : AndroidViewModel(app) {
    private var session: VehicleSession? = null
    private var key: ByteArray? = null
    private val mutable = MutableLiveData(ControllerState())
    val state: LiveData<ControllerState> = mutable
    val current get() = checkNotNull(mutable.value)

    fun show(message: String) {
        val s = session
        val ready = s?.ready == true
        val target = if (ready) s?.reading?.coerceIn(CurrentRegister.range)
            else if (s == null) null else current.target
        mutable.value = ControllerState(message, s?.name, key != null, ready, s?.reading, target)
    }

    fun changeKey(text: String?): Boolean {
        if (text != null && !text.matches(Regex("(?i)([0-9a-f]{32}){1,2}"))) return false
        key?.fill(0)
        key = text?.hex()
        show(if (key == null) "下次连接时使用车端按键配对" else "下次连接时使用自定义密钥")
        return true
    }

    fun connect(candidate: Candidate) {
        if (session != null) return
        val transport = GattTransport(getApplication(), candidate.device)
        session = VehicleSession(candidate.name, key, transport, MainTimer(), ::show) { message ->
            session = null
            show(message)
        }
        session?.connect()
    }

    fun select(value: Int) {
        if (current.editable && value in CurrentRegister.range)
            mutable.value = current.copy(target = value)
    }

    fun apply(confirmed: ControllerState) {
        if (confirmed === current && confirmed.canWrite) session?.applyCurrent(checkNotNull(confirmed.target))
    }

    fun refresh() = session?.refresh()
    fun disconnect() = session?.close()

    override fun onCleared() {
        key?.fill(0)
        disconnect()
    }
}

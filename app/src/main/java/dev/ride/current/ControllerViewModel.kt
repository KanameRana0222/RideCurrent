package dev.ride.current

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.security.MessageDigest
import java.util.concurrent.Executors
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import dev.ride.current.ble.Candidate
import dev.ride.current.ble.GattTransport
import dev.ride.current.ble.MainTimer
import dev.ride.current.protocol.CurrentRegister
import dev.ride.current.protocol.Calibration
import dev.ride.current.protocol.Field
import dev.ride.current.protocol.VehicleInfo
import dev.ride.current.protocol.hex
import dev.ride.current.session.VehicleSession

internal data class ControllerState(
    val message: String = "扫描附近的车辆，选择序列号进行配对",
    val name: String? = null,
    val manual: Boolean = false,
    val ready: Boolean = false,
    val reading: Int? = null,
    val target: Int? = null,
    val info: VehicleInfo = VehicleInfo(emptyMap()),
    val originals: Map<Field, Int> = emptyMap()
) {
    val editable get() = ready && reading != null
    val canWrite get() = editable && target != null && target != reading
}

internal class ControllerViewModel(app: Application) : AndroidViewModel(app) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var originals = emptyMap<Field, Int>()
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
        mutable.value = ControllerState(message, s?.name, key != null, ready, s?.reading, target,
            s?.info ?: VehicleInfo(emptyMap()), originals)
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
        val id = MessageDigest.getInstance("SHA-256").digest(candidate.name.uppercase().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val prefs = getApplication<Application>().getSharedPreferences("original-$id", Context.MODE_PRIVATE)
        fun load() = listOf(Field.DIS, Field.PROFILE).mapNotNull { field ->
            val raw = prefs.getInt(field.name, -1)
            if (field.voltage(raw) != null) field to raw else null
        }.toMap()
        originals = load()
        session = VehicleSession(candidate.name, key, transport, MainTimer(), ::show, { message ->
            session = null
            originals = emptyMap()
            show(message)
        }) { info, done ->
            val active = session
            worker.execute {
                val ok = runCatching {
                    val edit = prefs.edit()
                    info.values.forEach { (field, raw) ->
                        if (field.voltage(raw) != null && !prefs.contains(field.name)) edit.putInt(field.name, raw)
                    }
                    edit.putString("snapshot", "${System.currentTimeMillis()} ${info.values} ${info.scanned}").commit()
                }.getOrDefault(false)
                main.post {
                    if (active === session) {
                        if (ok) originals = load()
                        done(ok)
                    }
                }
            }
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
    val diagnosing get() = session?.diagnosing == true
    val diagnosticReport get() = session?.diagnosticReport
    var pendingExport: String? = null
    fun startDiagnostic(state: ControllerState) {
        if (state === current && state.ready) session?.startDiagnostic()
    }
    fun stopDiagnostic() = session?.stopDiagnostic()
    fun calibrate(state: ControllerState, change: Calibration) {
        if (state === current && state.ready) session?.calibrate(change)
    }
    fun disconnect() = session?.close()

    override fun onCleared() {
        key?.fill(0)
        disconnect()
        worker.shutdown()
    }
}

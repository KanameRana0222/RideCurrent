package dev.ride.current

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.google.android.material.tabs.TabLayout
import dev.ride.current.protocol.Field
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.ride.current.ble.Candidate
import dev.ride.current.ble.VehicleScanner
import dev.ride.current.databinding.DialogPairKeyBinding
import dev.ride.current.databinding.MainBinding

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {
    private lateinit var ui: MainBinding
    private val model by lazy { ViewModelProvider(this)[ControllerViewModel::class.java] }
    internal val reports = ReportExporter(this) { model }
    private var picker: AlertDialog? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it.isNotEmpty() && it.values.all { granted -> granted }) scan() else model.show("需要蓝牙扫描权限，请在设置中允许")
    }
    private val enable = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) scan() else model.show("蓝牙未开启")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = MainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        ui.connect.setOnClickListener { if (model.current.name == null) scan() else model.disconnect() }
        ui.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                ui.vehiclePage.isVisible = tab.position == 0
                ui.adjustPage.isVisible = tab.position == 1
                ui.settingsPage.isVisible = tab.position == 2
                ui.scroll.scrollTo(0, 0)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        ui.tabs.getTabAt(savedInstanceState?.getInt("page") ?: 0)?.select()
        val dialogs = CalibrationDialogs(this, model)
        ui.diagnosis.setOnClickListener {
            if (model.diagnosing) model.stopDiagnostic() else dialogs.diagnose()
        }
        ui.voltage.setOnClickListener { dialogs.choose(Field.DIS) }
        ui.profile.setOnClickListener { dialogs.choose(Field.PROFILE) }
        ui.restore.setOnClickListener { dialogs.restore() }
        ui.key.setOnClickListener { editKey() }
        ui.slider.isSaveEnabled = false
        ui.slider.addOnChangeListener { _, value, user -> if (user) model.select(value.toInt()) }
        ui.minus.setOnClickListener { model.select(ui.slider.value.toInt() - 1) }
        ui.plus.setOnClickListener { model.select(ui.slider.value.toInt() + 1) }
        ui.read.setOnClickListener { model.refresh() }
        ui.apply.setOnClickListener {
            val session = model.current
            val target = session.target ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle("应用 $target A？")
                .setMessage("车辆 ${session.name}\n最大电流：${session.reading} A → $target A")
                .setNegativeButton("取消", null)
                .setPositiveButton("写入") { _, _ ->
                    model.apply(session)
                }.show()
        }
        model.state.observe(this, ::render)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page", ui.tabs.selectedTabPosition)
        super.onSaveInstanceState(outState)
    }

    private fun render(state: ControllerState) = with(ui) {
        device.text = state.name ?: "未连接车辆"
        status.text = state.message
        progress.text = state.name?.let { "$it · ${state.message}" } ?: "请先在「车辆信息」中连接车辆\n${state.message}"
        hint.isVisible = state.name == null
        key.isVisible = state.name == null
        summary.text = state.summary()
        diagnosis.isEnabled = state.ready || model.diagnosing
        diagnosis.text = if (model.diagnosing) "停止扩展读取" else getString(R.string.diagnose)
        disInfo.text = state.detail(Field.DIS)
        profileInfo.text = state.detail(Field.PROFILE)
        voltage.isEnabled = state.canEdit(Field.DIS)
        profile.isEnabled = state.canEdit(Field.PROFILE)
        restore.isEnabled = state.restorable().isNotEmpty()
        connect.text = if (state.name == null) "扫描车辆" else "断开连接"
        connect.setIconResource(if (state.name == null) R.drawable.ic_scan else R.drawable.ic_disconnect)
        key.isEnabled = state.name == null
        key.text = if (!state.manual) "使用自定义密钥" else "已设置密钥 · 修改或清除"
        reading.text = getString(R.string.reading, state.reading ?: "—")
        read.isEnabled = state.ready
        slider.isEnabled = state.editable
        slider.value = state.target?.toFloat() ?: slider.valueFrom
        target.text = getString(R.string.amps, state.target ?: "—")
        minus.isEnabled = state.editable && slider.value > slider.valueFrom
        plus.isEnabled = state.editable && slider.value < slider.valueTo
        apply.isEnabled = state.canWrite
    }

    private fun editKey() {
        val content = DialogPairKeyBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("自定义配对密钥")
            .setMessage("仅在本次使用期间保留。清除后使用车端按键配对。")
            .setView(content.root)
            .setNegativeButton("取消", null)
            .setNeutralButton("清除") { _, _ ->
                model.changeKey(null)
            }.setPositiveButton("使用", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = content.keyField.text.toString().trim()
            if (!model.changeKey(text)) {
                content.keyInput.error = getString(R.string.key_error)
            } else {
                dialog.dismiss()
            }
        }
    }

    private fun scan() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
            else arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
        if (permissions.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            permission.launch(permissions)
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            ?: return model.show("此设备不支持蓝牙")
        if (!adapter.isEnabled) {
            enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return model.show("蓝牙扫描不可用")
        val rows = ArrayAdapter<String>(this, R.layout.vehicle_row)
        val found = mutableListOf<Candidate>()
        lateinit var discovery: VehicleScanner
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("正在扫描附近车辆…")
            .setAdapter(rows) { _, index ->
                discovery.stop()
                model.connect(found[index])
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("重新扫描", null).show()
        picker = dialog
        discovery = VehicleScanner(scanner, { candidate ->
            found.add(candidate)
            rows.add("${candidate.name}\n${candidate.device.address}")
            dialog.setTitle("选择车辆序列号")
        }) { error ->
            if (error == null) {
                dialog.setTitle(if (found.isEmpty()) "未找到车辆，请靠近后重试" else "选择车辆序列号")
            } else {
                dialog.dismiss()
                model.show(error)
            }
        }
        dialog.setOnDismissListener {
            discovery.stop()
            if (picker === dialog) picker = null
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            ui.root.post { if (!isDestroyed) scan() }
        }
        discovery.start()
    }

    override fun onStop() {
        picker?.dismiss()
        super.onStop()
    }

}

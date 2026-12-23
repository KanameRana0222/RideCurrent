package dev.ride.current

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.ride.current.protocol.DiagnosticReport
import java.io.File
import java.util.concurrent.Executors

internal class ReportExporter(private val activity: MainActivity, private val model: () -> ControllerViewModel) {
    private val txt = activity.registerForActivityResult(CreateDocument("text/plain"), ::save)
    private val json = activity.registerForActivityResult(CreateDocument("application/json"), ::save)
    private val app get() = activity.applicationContext

    fun choose(report: DiagnosticReport, share: Boolean) {
        val action = if (share) "分享" else "导出"
        MaterialAlertDialogBuilder(activity)
            .setTitle("$action 扩展读取结果")
            .setItems(arrayOf("TXT · 文本", "JSON · 结构化数据")) { _, index ->
                val structured = index == 1
                val contents = if (structured) report.json(BuildConfig.VERSION_NAME) else report.text(BuildConfig.VERSION_NAME)
                val name = "RideCurrent-${System.currentTimeMillis()}." + if (structured) "json" else "txt"
                if (share) {
                    shareFile(name, contents, if (structured) "application/json" else "text/plain")
                } else {
                    model().pendingExport = contents
                    runCatching { (if (structured) json else txt).launch(name) }.onFailure {
                        model().pendingExport = null
                        toast("无法打开系统文件选择器")
                    }
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun save(uri: Uri?) {
        val contents = model().pendingExport
        model().pendingExport = null
        if (uri == null) return
        if (contents == null) return toast("报告已失效，请重新导出")
        io.execute {
            val result = runCatching {
                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(contents) }
            }
            activity.runOnUiThread { toast(if (result.isSuccess) "报告已保存" else "保存失败，请检查存储空间或更换位置") }
        }
    }

    private fun shareFile(name: String, contents: String, mime: String) {
        io.execute {
            val result = runCatching {
                val dir = File(app.cacheDir, "reports").apply { mkdirs() }
                dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }
                    ?.forEach { it.delete() }
                val file = File(dir, name).apply { writeText(contents) }
                FileProvider.getUriForFile(app, "${app.packageName}.reports", file)
            }
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                runCatching {
                    val uri = result.getOrThrow()
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri(name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startActivity(Intent.createChooser(send, "分享诊断报告"))
                }.onFailure { toast("无法分享，请尝试导出文件") }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    private companion object {
        val io = Executors.newSingleThreadExecutor()
    }
}

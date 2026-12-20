package org.open2352.player.ui.album

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.open2352.player.BuildConfig
import org.open2352.player.meta.MetadataLogExporter
import org.open2352.player.meta.MetadataReport

/** Presentation attaches to the retained session; reports never retain an Activity. */
class MetadataFeedback(private val activity: Activity, private val session: DiscAlbumSession,
    private val toast: (String?) -> Unit, private val launch: (Intent) -> Unit,
    private val dialogShown: (AlertDialog) -> Unit = {}) {
    private var dialog: AlertDialog? = null
    private var showing: MetadataReport? = null
    private var active = false
    private var destroyed = false
    fun resume() { active = true; render() }
    fun stop() { active = false; dismissView() }
    fun destroy() { destroyed = true; dismissView() }
    private fun dismissView() { dialog?.setOnDismissListener(null); dialog?.dismiss(); dialog = null; showing = null }
    fun render() {
        if (active && !destroyed) session.exportOutcome?.let { session.exportOutcome = null; toast(it) }
        val report = session.pendingReport
        if (report !== showing) dismissView()
        if (!active || destroyed || report == null || dialog != null) return
        showing = report
        dialog = AlertDialog.Builder(activity).setTitle("元数据获取结果").setMessage(report.summary())
            .setPositiveButton("确定") { _, _ -> dismissReport(report) }
            .setNegativeButton("取消") { _, _ -> dismissReport(report) }
            .setNeutralButton("保存日志") { _, _ -> export(report); dismissReport(report) }
            .create().also { d ->
                d.setOnCancelListener { dismissReport(report) }
                d.setOnDismissListener { dialog = null; showing = null }
                d.show()
                org.open2352.player.ui.Fonts.bindDialog(d)
                dialogShown(d)
            }
    }
    private fun dismissReport(report: MetadataReport) { if (session.pendingReport === report) session.pendingReport = null }
    private fun export(report: MetadataReport) {
        val text = report.log(BuildConfig.VERSION_NAME, "Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT}; ${Build.MANUFACTURER} ${Build.MODEL}")
        val name = "Open2352-metadata-${report.startedAt}.txt"
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = activity.applicationContext.contentResolver
            runExport { MetadataLogExporter.saveDownloads(resolver, name, text); "日志已保存到 Download/$name" }
        } else {
            session.pendingLog = text
            try {
                launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"; putExtra(Intent.EXTRA_TITLE, name)
                })
            } catch (e: Exception) { session.pendingLog = null; toast("日志保存失败：${e.message}") }
        }
    }
    fun onDocumentResult(result: Int, data: Intent?) {
        val log = session.pendingLog ?: return
        session.pendingLog = null
        if (result != Activity.RESULT_OK || data?.data == null) { toast("已取消保存日志"); return }
        val resolver = activity.applicationContext.contentResolver
        val uri = data.data!!
        runExport { MetadataLogExporter.write(resolver, uri, log); "日志已保存：$uri" }
    }
    private fun runExport(work: () -> String) = exportInBackground(session, work)

    companion object {
        private fun exportInBackground(session: DiscAlbumSession, work: () -> String) {
            Thread({
                val message = try { work() } catch (e: Exception) { "日志保存失败：${e.message ?: e.javaClass.simpleName}" }
                Handler(Looper.getMainLooper()).post {
                    session.exportOutcome = message
                    session.lookupObserver?.invoke()
                }
            }, "metadata-log-export").start()
        }
    }
}

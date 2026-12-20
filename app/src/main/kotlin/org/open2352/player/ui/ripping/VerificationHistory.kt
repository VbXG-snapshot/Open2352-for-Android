// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.ui.ripping

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.open2352.player.R
import org.open2352.player.meta.MetadataLogExporter
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.ctdb.CtdbDirectAccess
import org.open2352.player.rip.verification.ctdb.CtdbDirectException
import org.open2352.player.rip.verification.ctdb.CtdbParity
import org.open2352.player.rip.verification.ctdb.CtdbWindow
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.open2352.player.rip.verification.LocalReferences
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbDirectConsent
import org.open2352.player.rip.verification.ctdb.CtdbDirectWorkflow
import org.open2352.player.rip.verification.ctdb.CtdbRepairControl
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload
import org.open2352.player.rip.verification.ctdb.CtdbVerdict
import org.open2352.player.rip.verification.ctdb.hexCrc
import org.open2352.player.rip.verification.ctdb.signed
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairFormat
import java.io.IOException
import java.util.concurrent.CancellationException

/** Actions belong to the selected history entry, never to the currently inserted medium. */
internal class VerificationHistory(
    private val activity: Activity, output: RipOutputAccess,
    private val consent: CtdbDirectConsent = CtdbDirectConsent.shared(activity),
    private val download: CtdbRecoveryDownload = CtdbRecoveryDownload(),
    private val publisher: RepairCopyPublisher = RepairCopyPublisher(output::allocateJob),
    val reportExport: ReportExport = ReportExport(),
    private val dialogShown: (AlertDialog) -> Unit = {}
) {
    companion object {
        const val REQUEST = 1007
        const val EXPORT_REQUEST = 1008
        internal val exportWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    }

    /** Retained across rotation, never in a Bundle. A job ID cannot identify one report. */
    class ReportExport {
        private var text: String? = null
        private var handled = false

        fun start(activity: Activity, entry: VerificationQueue.Entry) {
            if (text != null) return
            text = entry.text
            handled = false
            try {
                activity.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    putExtra(Intent.EXTRA_TITLE, "Open2352-${entry.id}.txt")
                }, EXPORT_REQUEST)
            } catch (_: RuntimeException) {
                text = null
                Toast.makeText(activity, "导出失败：无法打开系统文件选择器。", Toast.LENGTH_LONG).show()
            }
        }

        fun result(app: Context, code: Int, data: Intent?) {
            if (handled) return
            handled = true
            val snapshot = text
            fun finish(message: String) {
                text = null
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
            if (code != Activity.RESULT_OK) return finish("已取消导出报告。")
            if (snapshot == null) return finish("导出失败：请重新选择校验记录。")
            val uri = data?.data?.takeIf { it.scheme == "content" && !it.authority.isNullOrEmpty() }
                ?: return finish("导出失败：保存位置无效。")
            exportWorker.execute {
                val outcome = try {
                    MetadataLogExporter.write(app.contentResolver, uri, snapshot)
                    "报告已导出。"
                } catch (_: Exception) { "导出失败：请检查文件权限和剩余空间。" }
                Handler(Looper.getMainLooper()).post { finish(outcome) }
            }
        }
    }

    fun exportResult(code: Int, data: Intent?) {
        if (!closed) reportExport.result(app, code, data)
    }

    private data class Selection(val id: String, val database: VerificationDatabase,
                                 val candidate: ManualChoice? = null, val format: RepairFormat = RepairFormat.WAV)

    private data class ManualChoice(val entry: Ctdb.Entry, val offset: Int) {
        val label = "${entry.recordId?.let { "记录 $it" } ?: "旧版无记录 ID"} · CRC ${entry.crc32.hexCrc()} · " +
            "置信度 ${entry.confidence} · 偏移 ${offset.signed()} 样本帧"

        fun profile(): String = buildString {
            val xml = entry.evidence
            if (entry.allowsRawManual) appendLine("旧版无记录 ID 的原始矩阵仅支持零偏移。")
            else {
                requireNotNull(xml)
                appendLine("已用该记录的定位信息确定偏移。stride ${xml.xmlStride} · npar ${xml.npar}。")
            }
            appendLine("请打开与此参考对应的 ${CtdbRecovery.SYNDROME_BYTES} 字节 CUETools 2.2.6 完整 syndrome 文件。")
            append("将复验整盘 CRC 和恢复矩阵。")
            val tracks = xml?.trackCrcs
            append(if (tracks == null) "未提供轨级 CRC。" else "须同时通过 ${tracks.size} 轨的轨级 CRC 复验。")
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val app = activity.applicationContext
    private val refs by lazy { LocalReferences(app.noBackupFilesDir) }
    private var dialog: AlertDialog? = null
    private var pending: Selection? = null
    private var running: RipCommitGate? = null
    private var closed = false
    private var directRun: CtdbRepairControl? = null
    private val direct by lazy { CtdbDirectWorkflow(consent, download) }
    private var visible = false

    fun visible(value: Boolean) { visible = value }

    fun current(entry: VerificationQueue.Entry, state: CtdbVerdict) {
        if (!visible || closed || running != null || pending != null || dialog?.isShowing == true) return
        detail(entry, state)
    }

    fun close() {
        closed = true
        pending = null
        directRun?.cancel()
        running?.cancel()
        dialog?.dismiss()
    }

    private fun show(builder: AlertDialog.Builder) {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        dialog?.dismiss()
        dialog = builder.show().also(dialogShown)
    }
    private fun message(text: String) = show(AlertDialog.Builder(activity).setMessage(text)
        .setPositiveButton(android.R.string.ok, null))

    fun open() {
        if (running != null || pending != null) return
        VerificationJobs.worker.execute {
            val entries = VerificationQueue(app.noBackupFilesDir).entries()
            val states = entries.map { it.id }.distinct().associateWith { direct.read(it) }
            main.post {
                if (closed || !visible) return@post
                if (entries.isEmpty()) return@post message("暂无已完成的校验记录。")
                val labels = entries.map { it.text.substringBefore('\n') }.toTypedArray()
                show(AlertDialog.Builder(activity).setTitle("校验记录 · 最近 50 份")
                    .setItems(labels) { _, index ->
                        val entry = entries[index]
                        detail(entry, states[entry.id])
                    }
                    .setNegativeButton(android.R.string.cancel, null))
            }
        }
    }

    private fun activeAccess(state: CtdbVerdict): CtdbDirectAccess? {
        if (!consent.enabled || state.expiresAtMillis <= System.currentTimeMillis()) return null
        val access = consent.access()?.takeIf { it.revision == state.revision && it.service == state.service } ?: return null
        return try { access.checkActive(); access } catch (_: CtdbDirectException) { null }
    }

    // This is only an offline policy preview of a previously saved record. The worker
    // reopens the actual capture and revalidates its layout, SHA-256 and sidecar before use.
    private fun available(state: CtdbVerdict, access: CtdbDirectAccess): List<CtdbVerdict.Record> {
        if (state.records.any { it.matchCount != 0 }) return emptyList()
        val candidates = state.candidates
        val toc = candidates.firstOrNull()?.reference?.toc ?: return emptyList()
        val bounds = toc.split(':', limit = 101).map { it.toIntOrNull() ?: return emptyList() }
        if (bounds.size !in 2..100 || bounds.first() != 0 || bounds.last() * 2352L != state.pcmBytes) return emptyList()
        val tracks = bounds.zipWithNext().mapIndexed { i, (a, b) -> VerificationTrack(i + 1, a, b, true) }
        val layout = VerificationDiscLayout(tracks, bounds.last())
        return candidates.filter { item ->
            val candidate = CtdbRecoveryDownload.Candidate(state.jobId, layout, item.reference, item.repairOffset,
                state.format ?: RepairFormat.WAV, completeAndPublishable = true, allReferencesMismatched = true)
            val binding = download.preview(candidate, access)
            binding != null && binding.downloadBytes == item.downloadBytes &&
                (binding.trackCrcs == null || binding.trackCrcs.size == tracks.size)
        }
    }

    /** An approval prompt must not outlive the grant or the PCM. Cancel just this
     * dialog when the token is revoked, never a newer dialog or an offline picker. */
    private fun guarded(builder: AlertDialog.Builder, state: CtdbVerdict) {
        val access = activeAccess(state) ?: return message("任务已过期或联网授权已失效。")
        show(builder)
        val shown = dialog ?: return
        val dismiss = Runnable { if (dialog === shown && shown.isShowing) shown.dismiss() }
        val subscription = try { access.onRevoke { main.post(dismiss) } }
            catch (_: CtdbDirectException) { shown.dismiss(); return }
        main.postDelayed(dismiss, (state.expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0L))
        shown.setOnDismissListener {
            subscription.close()
            main.removeCallbacks(dismiss)
        }
    }

    private fun reportDialog(title: String, entry: VerificationQueue.Entry): AlertDialog.Builder {
        val builder = AlertDialog.Builder(activity)
        val header = LinearLayout(builder.context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(ThemeUtils.dp(context, 24f), ThemeUtils.dp(context, 8f), ThemeUtils.dp(context, 8f), 0)
            addView(TextView(context).apply { text = title; textSize = 20f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context, null, android.R.attr.buttonBarButtonStyle).apply {
                text = "导出报告"
                setOnClickListener {
                    show(AlertDialog.Builder(activity).setTitle("导出报告")
                        .setMessage("报告包含本地文件路径。请保存到可信位置，分享前注意检查。")
                        .setPositiveButton("选择保存位置") { prompt, _ ->
                            if (!closed && dialog === prompt && dialog?.isShowing == true) reportExport.start(activity, entry)
                        }
                        .setNegativeButton(android.R.string.cancel, null))
                }
            })
        }
        return builder.setCustomTitle(header)
    }

    private fun detail(entry: VerificationQueue.Entry, state: CtdbVerdict?) {
        if (state == null || entry.id != state.jobId || entry.verdictVersion != state.version)
            return manual(entry, unlinked = true)
        val access = activeAccess(state)
        val records = if (access == null || !consent.downloadEnabled) emptyList() else available(state, access)
        val inactive = when {
            state.expiresAtMillis <= System.currentTimeMillis() -> "暂存已过期。"
            !consent.enabled -> "当前版本的 CTDB 联网功能不可用。"
            access == null -> "原联网授权已失效。"
            consent.downloadEnabled && state.candidates.isNotEmpty() && records.isEmpty() -> "当前恢复下载不可用。"
            else -> null
        }
        val builder = reportDialog("CTDB 校验结果", entry)
            .setMessage(buildString {
                if (inactive != null) appendLine("$inactive 以下仅为历史记录。\n")
                if (consent.enabled && !consent.downloadEnabled) appendLine(activity.getString(R.string.rip_ctdb_direct_lookup_only))
                append(displayText(entry.text))
            })
            .setNeutralButton("高级离线导入") { _, _ -> manual(entry) }
            .setNegativeButton(android.R.string.cancel, null)
        if (inactive != null || !state.retryable && records.isEmpty()) return show(builder)
        if (state.retryable) builder.setPositiveButton("重试查询") { _, _ -> process(state, null) }
        else builder.setPositiveButton("选择修复参考") { _, _ -> choose(state, records) }
        guarded(builder, state)
    }

    private fun choose(state: CtdbVerdict, records: List<CtdbVerdict.Record>) {
        val labels = records.map { record ->
            val r = record.reference
            "记录 ${r.recordId} · ${r.entry.crc32.hexCrc()} · 置信度 ${r.entry.confidence}/${state.totalConfidence} · " +
                "偏移 ${requireNotNull(record.repairOffset).signed()} 样本帧 · ${record.downloadBytes} 字节"
        }.toTypedArray()
        guarded(AlertDialog.Builder(activity).setTitle("选择 CTDB 参考记录").setItems(labels) { _, index ->
            val record = records[index]
            val formats = state.format?.let { listOf(it) } ?: RepairFormat.entries
            guarded(AlertDialog.Builder(activity).setTitle("选择修复副本格式")
                .setItems(formats.map { it.name }.toTypedArray()) { _, choice ->
                    val offer = state.offer(record.reference.recordId, formats[choice])
                    val binding = offer.confirmation.binding
                    guarded(AlertDialog.Builder(activity).setTitle("确认 CTDB 修复")
                        .setMessage("任务 ${state.jobId}\n${labels[index]}\nstride ${binding.xmlStride} · npar ${binding.npar} · 输出 ${binding.format} 副本\n" +
                            "请至少预留 ${3 * state.pcmBytes} 字节空间。仅下载恢复数据，不上传音频。复验通过才发布，" +
                            "不会覆盖原文件。修复不保证成功。")
                        .setPositiveButton("下载并生成修复副本") { _, _ -> process(state, offer) }
                        .setNegativeButton(android.R.string.cancel, null), state)
                }.setNegativeButton(android.R.string.cancel, null), state)
        }.setNegativeButton(android.R.string.cancel, null), state)
    }

    private fun process(state: CtdbVerdict, offer: CtdbVerdict.Offer?) {
        if (closed || !visible || running != null || pending != null) return
        if (activeAccess(state) == null) return message("任务已过期或联网授权已失效。")
        val control = CtdbRepairControl()
        directRun = control
        running = control.gate
        show(AlertDialog.Builder(activity).setMessage("正在核对原始音频、有效期和授权…")
            .setCancelable(false).setNegativeButton(android.R.string.cancel) { _, _ -> control.cancel() })
        VerificationJobs.worker.execute {
            var error: String? = null
            val result = try {
                if (offer == null) {
                    main.post { if (directRun === control) dialog?.setMessage("正在查询和比对 CTDB…") }
                    direct.retryReport(state, control.gate::isCancelled)
                } else direct.repairReport(offer, publisher, control) { phase ->
                    main.post {
                        if (!closed && directRun === control) dialog?.setMessage(if (phase == CtdbVerdict.Phase.DOWNLOADING)
                            "正在下载恢复数据…" else "正在修复、复验并发布副本…")
                    }
                }
            } catch (_: CancellationException) { null }
              catch (_: IllegalStateException) {
                  error = "任务、音频或授权已变化，或修复空间不足。请重新查看校验记录。"; null
              } catch (_: Exception) {
                  error = "操作失败，请检查联网授权、存储权限和空间后查看校验记录。"; null
              }
            main.post {
                if (closed || directRun !== control) return@post
                running = null
                directRun = null
                dialog?.dismiss()
                if (!visible) return@post
                if (result != null) detail(result.entry, result.verdict)
                else error?.let(::message)
            }
        }
    }

    private fun displayText(text: String) = if (consent.downloadEnabled) text else CtdbVerdict.lookupOnlyText(text)

    private fun manual(entry: VerificationQueue.Entry, unlinked: Boolean = false) {
        show(reportDialog("本地校验记录", entry)
            .setMessage(buildString {
                if (unlinked) appendLine("此报告未关联当前联网判定，仅供查看和导出。\n")
                append(displayText(entry.text))
                append("\n\n暂存有效期内可选取有权使用的本地参考文件。不会发送网络请求。")
            })
            .setPositiveButton("CTDB XML") { _, _ -> pick(Selection(entry.id, VerificationDatabase.CTDB)) }
            .setNegativeButton(android.R.string.cancel, null))
    }

    private fun pick(selection: Selection) {
        if (closed || pending != null || running != null) return
        pending = selection
        try {
            activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            }, REQUEST)
        } catch (_: android.content.ActivityNotFoundException) {
            pending = null
            message("未找到系统文件选择器。")
        }
    }

    fun result(code: Int, data: Intent?) {
        val request = pending ?: return
        pending = null
        val uri = data?.data ?: return
        if (closed || code != Activity.RESULT_OK || uri.scheme != "content") return
        val gate = RipCommitGate()
        running = gate
        show(AlertDialog.Builder(activity).setMessage(if (request.candidate == null) "正在比对参考文件…" else "正在修复并复验副本…")
            .setCancelable(false).setNegativeButton(android.R.string.cancel) { _, _ -> gate.cancel() })
        VerificationJobs.worker.execute {
            val result = try {
                (app.contentResolver.openInputStream(uri) ?: throw IOException()).use { input ->
                    if (request.candidate == null) refs.compare(request.id, request.database, input, gate::isCancelled)
                    else {
                        val selected = request.candidate
                        check(refs.offsetFor(request.id, selected.entry) == selected.offset)
                        LocalReferences.Comparison(refs.repair(request.id, selected.entry, input, true,
                            request.format, publisher, gate), emptyList())
                    }
                }
            } catch (_: CancellationException) { null }
              catch (_: IllegalStateException) { LocalReferences.Comparison("任务已过期、暂存不完整或原始音频已变化。", emptyList()) }
              catch (_: IllegalArgumentException) { LocalReferences.Comparison("参考数据无效、与此盘不符或不在支持的恢复范围内。", emptyList()) }
              catch (_: Exception) { LocalReferences.Comparison("读取或写入失败，请检查文件权限、空间和校验记录。", emptyList()) }
            // Freeze the exact XML entry and resolved offset together on the serial worker.
            val choices = result?.candidates.orEmpty().mapNotNull { entry ->
                val offset = refs.offsetFor(request.id, entry) ?: return@mapNotNull null
                val xml = entry.evidence
                if (entry.confidence < 2 || offset !in -CtdbWindow.MAX_REPAIR_OFFSET..CtdbWindow.MAX_REPAIR_OFFSET)
                    return@mapNotNull null
                if (entry.allowsRawManual) {
                    if (offset != 0) return@mapNotNull null
                } else if (entry.recordId == null || xml == null || !CtdbParity.supports(xml.xmlStride, xml.npar) ||
                    xml.locator?.size != xml.npar * 2) return@mapNotNull null
                ManualChoice(entry, offset)
            }
            main.post {
                if (closed || running !== gate) return@post
                running = null
                dialog?.dismiss()
                if (result == null || gate.isCancelled() && request.candidate == null) return@post
                if (choices.isEmpty()) message(result.text) else {
                    show(AlertDialog.Builder(activity).setTitle("CTDB 本地比对").setMessage(result.text)
                        .setPositiveButton("选择修复参考") { _, _ -> selectCandidate(request, choices) }
                        .setNegativeButton(android.R.string.cancel, null))
                }
            }
        }
    }

    private fun selectCandidate(request: Selection, choices: List<ManualChoice>) {
        val labels = choices.map { it.label }.toTypedArray()
        show(AlertDialog.Builder(activity).setTitle("选择参考记录").setItems(labels) { _, index ->
            val selected = choices[index]
            val chosen = request.copy(candidate = selected)
            show(AlertDialog.Builder(activity).setTitle("确认修复副本")
                .setMessage("任务 ${request.id}\n${selected.label}\n\n${selected.profile()}\n" +
                    "置信度来自所选文件，不代表来源可信。不会覆盖原文件。请选择输出格式后打开恢复文件。")
                .setPositiveButton("WAV 副本") { _, _ -> pick(chosen) }
                .setNeutralButton("FLAC 副本") { _, _ -> pick(chosen.copy(format = RepairFormat.FLAC)) }
                .setNegativeButton(android.R.string.cancel, null))
        }.setNegativeButton(android.R.string.cancel, null))
    }
}

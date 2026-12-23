// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.UUID
import kotlin.io.encoding.Base64
import org.open2352.player.rip.verification.publication.RepairFormat

/** A lookup result is not a grant. Each user decision is bound to one persisted snapshot.
 * Keep the exact ID-specific witness even when other records have the same CRC. */
internal data class CtdbVerdict(
    val jobId: String, val revision: Long, val captureDigest: String, val expiresAtMillis: Long,
    val pcmBytes: Long, val status: Status, val records: List<Record> = emptyList(),
    val failure: CtdbDirectException.Kind? = null, val phase: Phase = Phase.COMPARED,
    val selectedId: Long? = null, val format: RepairFormat? = null,
    val outputs: Map<Int, String> = emptyMap(), val details: String = "",
    val version: String = UUID.randomUUID().toString(),
    val service: CtdbService? = null, val snapshot: CtdbSnapshot? = null
) {
    companion object {
        private const val OFFER = "可尝试修复，需逐次确认"
        private const val INTERRUPTED = "下载中断，需重新确认"

        private val recoveryPrompt = Regex("^($OFFER|$INTERRUPTED)$", RegexOption.MULTILINE)

        /** Replace only standalone action lines, never paths or the exported snapshot. */
        fun lookupOnlyText(text: String) = recoveryPrompt.replace(text) {
            if (it.value == OFFER) "未修复" else "下载中断"
        }
    }

    enum class Status { FAILED, INCOMPLETE, NOT_LISTED, MATCHED, MISMATCHED, PARTIAL_REFERENCE }
    enum class Phase { COMPARED, DOWNLOADING, REPAIRING, CANCELLED, FAILED, PARTIAL, PUBLISHED }
    data class Record(val reference: CtdbDirectEntry, val matchCount: Int, val matchOffset: Int?,
                      val repairOffset: Int? = null, val downloadBytes: Int = 0)
    class Offer internal constructor(val version: String, val captureDigest: String,
                                    val confirmation: CtdbRecoveryDownload.Confirmation)

    val totalConfidence = CtdbDirectLookup(records.map { it.reference }).totalConfidence
    val retryable get() = status == Status.FAILED && failure != CtdbDirectException.Kind.NOT_AUTHORIZED
    // A new click is mandatory after interruption. Once selected, keep that exact
    // record and format: the publication journal reconciles only that operation.
    val candidates get() = if (status == Status.MISMATCHED && phase != Phase.PUBLISHED &&
        snapshot == null && (service == null || service.protocol == 0)) {
        records.filter { it.reference.entry.checksumSupported && it.reference.entry.profileNote == null &&
            it.repairOffset != null && it.downloadBytes > 0 && (selectedId == null || selectedId == it.reference.recordId) }
    } else emptyList()

    fun offer(id: Long, format: RepairFormat): Offer {
        require(this.format == null || this.format == format)
        val selected = requireNotNull(candidates.singleOrNull { it.reference.recordId == id })
        val r = selected.reference
        val binding = CtdbRecoveryDownload.Binding(revision, jobId, r.toc, id, r.entry.crc32, r.entry.confidence,
            requireNotNull(selected.repairOffset), r.xmlStride, r.npar, Base64.encode(requireNotNull(r.locator)),
            requireNotNull(r.hasParity), r.trackCrcs, format)
        require(binding.downloadBytes == selected.downloadBytes)
        return Offer(version, captureDigest, CtdbRecoveryDownload.Confirmation(binding, expiresAtMillis))
    }

    fun describe() = buildString {
        // Re-evaluate the stored profile, not just the old verdict: earlier snapshots
        // could attach another record's CRC hit to an unverified window.
        val comparable = records.filter { it.reference.entry.checksumSupported }
        val mirror = service?.takeIf { it.readOnlyMirror }
        val test = mirror?.testService == true
        val complete = !test && comparable.size == records.size && status in listOf(Status.MATCHED, Status.MISMATCHED) &&
            (mirror == null && snapshot == null || snapshot?.complete == true)
        val profileLines = mutableSetOf<String>()
        if (mirror != null) {
            appendLine("CTDB 自建镜像：${mirror.origin.rawAuthority} · 运营方：${mirror.operator} · 协议 ${mirror.protocol}")
            if (test) appendLine("局域网明文测试，未经身份验证，仅供参考")
            if (snapshot == null) appendLine("数据版本与完整性未知")
            else if (test) appendLine("数据版本 ${snapshot.version} · 覆盖范围未确认")
            else appendLine("数据版本 ${snapshot.version} · " + if (snapshot.complete) "镜像完整" else "镜像不完整或结果已过滤")
        }
        append("CTDB：")
        appendLine(when {
            records.isNotEmpty() && comparable.isEmpty() -> "CRC 窗口不受支持，未比对"
            status == Status.FAILED -> failure?.reason() ?: "查询失败"
            status == Status.INCOMPLETE -> "整盘覆盖不足，未比对"
            status == Status.NOT_LISTED -> if (mirror == null) "未收录" else "本镜像无对应参考"
            status == Status.MATCHED && comparable.any { it.matchCount > 0 } ->
                if (mirror != null) "整盘 CRC 与镜像记录匹配 · 原始抓轨未修复" else "整盘校验通过 · 原始抓轨未修复"
            test && status == Status.PARTIAL_REFERENCE && records.isEmpty() -> "本镜像暂无对应参考，无法判断完整结果"
            test && status == Status.PARTIAL_REFERENCE -> "本次返回的记录中未找到匹配，无法判断完整结果"
            status == Status.PARTIAL_REFERENCE && records.isEmpty() -> "本次返回无参考，无法判断完整结果"
            status == Status.PARTIAL_REFERENCE -> "仅所返回的可比记录不匹配，无法判断完整结果"
            !complete -> "可比对的记录均不匹配，其他记录未比对"
            else -> "整盘不匹配"
        })
        for (record in records) {
            val r = record.reference
            val note = r.entry.profileNote
            append("记录 ${r.recordId} · ")
            if (note != null) {
                // Keep the profile note on the record itself, even for snapshots that
                // predate details. Do not repeat the same note from a newer snapshot.
                profileLines.add("记录 ${r.recordId} · $note")
                append("$note · ")
            }
            append("${r.entry.crc32.hexCrc()} · 置信度 ${r.entry.confidence}")
            if (complete) append("/$totalConfidence")
            if (!r.entry.checksumSupported) {
                appendLine()
                continue
            }
            val repairOffset = record.repairOffset.takeIf { note == null }
            append(" · ")
            appendLine(when {
                record.matchOffset != null -> "匹配偏移 ${record.matchOffset.signed()} 样本帧"
                record.matchCount > 1 -> "匹配，偏移不唯一（${record.matchCount} 个）"
                repairOffset != null -> "不匹配 · 定位偏移 ${repairOffset.signed()} 样本帧"
                else -> "不匹配"
            })
            val offset = record.matchOffset ?: repairOffset
            if (offset != null) {
                val row = CtdbWindow.ROW_BYTES.toLong()
                val start = row + offset * 4L
                val end = start + (pcmBytes / row - 2) * row
                appendLine("保护字节 [$start, $end)；首 $start、尾 ${pcmBytes - end} 字节未覆盖")
            }
        }
        val selectedUnsupported = selectedId != null && records.any {
            it.reference.recordId == selectedId && !it.reference.entry.checksumSupported
        }
        if (selectedId != null && !selectedUnsupported) appendLine("已选记录 $selectedId · $format")
        append(when (phase) {
            Phase.COMPARED -> if (candidates.isNotEmpty()) OFFER else "未修复"
            Phase.DOWNLOADING -> INTERRUPTED
            Phase.REPAIRING -> "修复中断，发布状态未知；请核对副本，不重复发布"
            Phase.CANCELLED -> "本次操作已取消"
            Phase.FAILED -> "本次操作失败：${failure?.reason() ?: "修复、复验或写入失败"}"
            Phase.PARTIAL -> "未完成全部发布，不重复发布"
            Phase.PUBLISHED -> if (selectedUnsupported || comparable.isEmpty()) "已发布 $format 副本，CRC 窗口未验证"
                else "CTDB 复验通过，已发布 $format 副本"
        })
        if (details.isNotBlank()) for (line in details.lineSequence()) {
            if (line !in profileLines) append("\n$line")
        }
        for ((number, location) in outputs) append("\n轨 $number · $location")
    }
}

internal fun Int.signed() = if (this > 0) "+$this" else toString()
internal fun Long.hexCrc() = toString(16).padStart(8, '0')
internal fun CtdbDirectException.Kind.reason() = when (this) {
    CtdbDirectException.Kind.NOT_AUTHORIZED -> "联网未获准或同意已撤销"
    CtdbDirectException.Kind.UNSUPPORTED -> "布局或恢复参数不受支持"
    CtdbDirectException.Kind.TOO_LARGE -> "响应过大"
    CtdbDirectException.Kind.PROTOCOL -> "协议错误或记录身份不符"
    CtdbDirectException.Kind.NETWORK -> "网络失败"
    CtdbDirectException.Kind.TLS -> "TLS 验证失败"
    CtdbDirectException.Kind.RATE_LIMITED -> "请求受限，请稍后重试"
    CtdbDirectException.Kind.SERVER -> "服务端错误"
    CtdbDirectException.Kind.BUSY -> "查询繁忙，请稍后重试"
}

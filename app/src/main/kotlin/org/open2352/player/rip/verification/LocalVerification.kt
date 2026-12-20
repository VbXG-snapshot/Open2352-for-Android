// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbDirectLimits
import org.open2352.player.rip.verification.ctdb.CtdbVerdict
import org.open2352.player.rip.verification.net.*
import org.open2352.player.rip.verification.publication.RepairVerification
import java.io.IOException

/** Process only the immutable capture; never consult current media or current UI options. */
object LocalVerification {
    private const val REPORTED_PATCHES = 64
    private fun Long.hex() = toString(16).padStart(8, '0')

    internal fun repairDetails(checked: RepairVerification) = buildString {
        appendLine("CRC ${checked.beforeCrc.hex()} → ${checked.afterCrc.hex()} · stride ${checked.xmlStride} · npar ${checked.npar}")
        appendLine("保护字节 [${checked.startByte}, ${checked.endExclusive})；" +
            "首 ${checked.startByte}、尾 ${checked.totalBytes - checked.endExclusive} 字节未覆盖")
        append("纠错 ${checked.patches.size} 处，字节位置：")
        checked.patches.joinTo(this, limit = REPORTED_PATCHES, truncated = "…（仅列前 $REPORTED_PATCHES 处）") {
            it.byteOffset.toString()
        }
        appendLine()
        if (checked.trackCrcs == null) appendLine("未提供轨级 CRC")
        else checked.trackCrcs.forEachIndexed { i, crc -> appendLine("轨 ${i + 1} CRC ${crc.hex()} 复验通过") }
    }

    internal fun interface LookupProvider { fun lookup(op: Lookup): LookupResult }

    /** An absent ID is an independent offline record, not a common null identity. */
    internal fun byRecordId(entries: List<Ctdb.Entry>): List<Ctdb.Entry> {
        val seen = mutableMapOf<Long, Ctdb.Entry>()
        return entries.filter { entry ->
            val previous = entry.recordId?.let { seen.put(it, entry) }
            require(previous == null || (previous.crc32 == entry.crc32 && previous.tocId == entry.tocId &&
                previous.confidence == entry.confidence)) {
                "Conflicting CTDB record ID"
            }
            previous == null
        }
    }

    fun report(lease: VerificationJobStore.Lease, cancellation: VerificationCancellation): String =
        render(lease, cancellation, null, null)

    internal fun compare(lease: VerificationJobStore.Lease, cancellation: VerificationCancellation,
                         provider: LookupProvider): String = render(lease, cancellation, provider, null)

    internal fun directReport(lease: VerificationJobStore.Lease, cancellation: VerificationCancellation,
                              verdict: CtdbVerdict): String =
        render(lease, cancellation, null, verdict.describe())

    private fun StringBuilder.references(jobId: String, layout: VerificationDiscLayout,
                                         provider: LookupProvider?, stop: VerificationCancellation): List<Reference> {
        stop.checkActive()
        val denied = "CTDB 在线查询未获准，未与 CTDB 比对"
        if (provider == null) {
            appendLine(denied)
            return emptyList()
        }
        val op = try { Lookup(jobId, VerificationDatabase.CTDB, layout) } catch (_: IllegalArgumentException) {
            appendLine("CTDB 布局不支持")
            return emptyList()
        }
        try {
            val result = provider.lookup(op)
            stop.checkActive()
            when (result.status) {
                LookupStatus.OK -> {
                    if (result.records.size <= CtdbDirectLimits.ENTRIES) return result.records
                    appendLine("CTDB 记录超出本机比对上限，未比对（${result.records.size} 条，上限 ${CtdbDirectLimits.ENTRIES} 条）")
                }
                LookupStatus.NOT_AUTHORIZED -> appendLine(denied)
                LookupStatus.NO_REFERENCE -> appendLine("CTDB 未收录")
            }
        } catch (_: LookupProtocolException) { appendLine("CTDB 响应解析失败") }
          catch (_: IOException) { appendLine("CTDB 网络失败") }
        return emptyList()
    }

    private fun render(lease: VerificationJobStore.Lease, cancellation: VerificationCancellation,
                       provider: LookupProvider?, direct: String?): String {
        cancellation.checkActive()
        val capture = CaptureManifest.parse(lease) ?: return "${lease.jobId}：校验清单不受支持"
        val fields = capture.fields
        val layout = capture.layout
        val sources = lease.tracks.associate { it.track.number to it.pcm }
        val eligibility = VerificationEligibility(layout, lease.selectedTracks.map { it.number }.toSet(), sources.keys, false)
        return buildString {
            appendLine("原始抓轨 ${lease.jobId}")
            appendLine("${fields["mode"]} · 已保留 ${sources.size}/${lease.selectedTracks.size} 轨")
            for (selected in lease.selectedTracks) {
                cancellation.checkActive()
                val number = selected.number
                appendLine("轨 $number · LBA [${selected.beginLba}, ${selected.endLbaExclusive})")
                if (eligibility.trackBlock(number) != null) {
                    appendLine("未发布，覆盖不足")
                    continue
                }
                val artifact = lease.tracks.single { it.track.number == number }
                appendLine(artifact.output)
                appendLine(artifact.quality)
            }
            if (!lease.canProcessIndependently()) appendLine(VerificationJobStore.LEGACY_BLOCK)
            else if (fields["ctdb"] != "true") appendLine("此旧任务未启用 CTDB，未执行比对。原文件未改动。")
            else {
                val toc = Ctdb.tocId(layout)
                appendLine("CTDB ${toc ?: "布局不支持"}")
                if (toc != null) {
                    val crc = if (eligibility.discBlock == null) Ctdb.checksum(layout, sources, cancellation) else null
                    appendLine(if (crc == null) "整盘覆盖不足" else "CTDBID=${crc.hex()}")
                    if (direct != null) appendLine(direct)
                    else if (crc != null) {
                        val entries = references(lease.jobId, layout, provider, cancellation).map {
                            Ctdb.Entry(toc, it.checksum, it.confidence)
                        }
                        if (entries.isNotEmpty()) {
                            val matches = Ctdb.matchSummaries(layout, sources, cancellation, entries)
                            if (matches == null) appendLine("无法比对参考记录")
                            else for (entry in entries) {
                                cancellation.checkActive()
                                val offsets = matches[entry.crc32]
                                val verdict = when (offsets?.count) {
                                    null -> "不匹配"
                                    1 -> "匹配，偏移 ${offsets.uniqueOffset} 帧"
                                    else -> "匹配，偏移不唯一"
                                }
                                appendLine("${entry.crc32.hex()} $verdict，置信度 ${entry.confidence}")
                            }
                        }
                    }
                }
            }
            append("未修复、未提交。校验和不代表无误认证。")
        }
    }
}

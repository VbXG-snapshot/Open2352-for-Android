// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationOffset
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbVerdict
import org.open2352.player.rip.verification.net.*
import java.io.IOException

/** Process only the immutable capture; never consult current media or current UI options. */
object LocalVerification {
    private fun Long.hex() = toString(16).padStart(8, '0')

    internal fun interface LookupProvider { fun lookup(op: Lookup): LookupResult }

    /** An absent ID is an independent offline record, not a common null identity. */
    internal fun byRecordId(entries: List<Ctdb.Entry>): List<Ctdb.Entry> {
        val seen = mutableMapOf<Long, Ctdb.Entry>()
        return entries.filter { entry ->
            val previous = entry.recordId?.let { seen.put(it, entry) }
            require(previous == null || (previous.crc32 == entry.crc32 && previous.tocId == entry.tocId &&
                previous.confidence == entry.confidence)) { "Conflicting CTDB record ID" }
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

    private fun render(lease: VerificationJobStore.Lease, cancellation: VerificationCancellation,
                       provider: LookupProvider?, direct: String?): String {
        cancellation.checkActive()
        val capture = CaptureManifest.parse(lease) ?: return "${lease.jobId}：校验清单不受支持"
        val fields = capture.fields
        val layout = capture.layout
        val sources = lease.tracks.associate { it.track.number to it.pcm }
        val eligibility = VerificationEligibility(layout, lease.selectedTracks.map { it.number }.toSet(), sources.keys, false)
        val offset = fields["offset"]?.toIntOrNull()?.let { VerificationOffset.Known(it) } ?: VerificationOffset.Unknown
        val ar = fields["ar"] == "true"
        val ctdb = fields["ctdb"] == "true"
        val id = if (ar) AccurateRip.discId(layout) else null
        return buildString {
            appendLine("原始抓轨 ${lease.jobId}")
            appendLine("${fields["mode"]} · 已保留 ${sources.size}/${lease.selectedTracks.size} 轨")
            fun references(database: VerificationDatabase, label: String): List<Reference> {
                cancellation.checkActive()
                if (provider == null) {
                    appendLine("$label 在线查询未获准")
                    return emptyList()
                }
                val op = try { Lookup(lease.jobId, database, layout) } catch (_: IllegalArgumentException) {
                    appendLine("$label 布局不支持")
                    return emptyList()
                }
                try {
                    val result = provider.lookup(op)
                    cancellation.checkActive()
                    when (result.status) {
                        LookupStatus.OK -> return result.records
                        LookupStatus.NOT_AUTHORIZED -> appendLine("$label 在线查询未获准")
                        LookupStatus.NO_REFERENCE -> appendLine("$label 未收录")
                    }
                } catch (_: LookupProtocolException) { appendLine("$label 响应解析失败") }
                  catch (_: IOException) { appendLine("$label 网络失败") }
                return emptyList()
            }
            if (ar) appendLine("AccurateRip ${id ?: "布局不支持"}")
            val pressings = if (id != null) references(VerificationDatabase.ACCURATE_RIP, "AccurateRip") else emptyList()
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
                if (id != null) {
                    if (offset is VerificationOffset.Known) {
                        val sums = AccurateRip.checksum(layout, number, sources, offset, cancellation)
                        appendLine(if (sums == null) "偏移后覆盖不足" else
                            "偏移 ${offset.sampleFrames} 帧 · V1=${sums.v1.hex()} V2=${sums.v2.hex()}")
                        val records = pressings.filter { it.track == number }
                        if (pressings.isNotEmpty() && records.isEmpty()) appendLine("该轨未收录")
                        val offsets = records.map { it.offset }.distinct()
                        if (offsets.size > 8) {
                            appendLine("参考偏移数量超过限制，未比对")
                            continue
                        }
                        for ((delta, group) in records.groupBy { it.offset }) {
                            val shifted = offset.sampleFrames.toLong() + delta
                            val checks = when {
                                delta == 0 -> sums
                                shifted !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> null
                                else -> AccurateRip.checksum(layout, number, sources, VerificationOffset.Known(shifted.toInt()), cancellation)
                            }
                            for (ref in group) {
                                val status = when {
                                    checks == null -> "覆盖不足"
                                    ref.checksum == (if (ref.version == 1) checks.v1 else checks.v2) -> "匹配"
                                    else -> "不匹配"
                                }
                                appendLine("V${ref.version} $status，置信度 ${ref.confidence}，压片偏移 $delta，参考 ${ref.checksum.hex()}")
                            }
                        }
                    } else appendLine("光驱偏移未知，未计算轨道校验和")
                }
            }
            if (ctdb) {
                val toc = Ctdb.tocId(layout)
                appendLine("CTDB ${toc ?: "布局不支持"}")
                if (toc != null) {
                    val crc = if (eligibility.discBlock == null) Ctdb.checksum(layout, sources, cancellation) else null
                    appendLine(if (crc == null) "整盘覆盖不足" else "CTDBID=${crc.hex()}")
                    if (direct != null) appendLine(direct)
                    else if (crc != null) {
                        val entries = references(VerificationDatabase.CTDB, "CTDB").map {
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

// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.signed
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.*
import org.open2352.player.rip.verification.repair.CtdbRecovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

internal class CaptureManifest private constructor(val fields: Map<String, String>, val layout: VerificationDiscLayout) {
    companion object {
        fun parse(lease: VerificationJobStore.Lease): CaptureManifest? {
            if (lease.metadata.length !in 1..8192) return null
            val fields = mutableMapOf<String, String>()
            for (field in lease.metadata.split(';')) {
                val key = field.substringBefore('=')
                if (key.isEmpty() || '=' !in field || fields.put(key, field.substringAfter('=')) != null) return null
            }
            if (fields["v"] != "1" || fields["source"] != "original") return null
            val raw = fields["layout"] ?: return null
            if (raw.length !in 1..4096) return null
            val descriptors = raw.split('|', limit = 101).map { entry ->
                val parts = entry.split(':', limit = 4).map { it.toIntOrNull() ?: return null }
                if (parts.size != 3 || parts[1] !in 0..255) return null
                TocDescriptor(0, parts[1], parts[0], 0, parts[2])
            }
            if (descriptors.size !in 2..100) return null
            val layout = DiscSnapshot(descriptors.first().number, descriptors[descriptors.lastIndex - 1].number,
                true, descriptors).layout ?: return null
            if (!layout.tracks.containsAll(lease.selectedTracks)) return null
            return CaptureManifest(fields, layout)
        }
    }
}

/** User-selected, untrusted local inputs. No URI, network identity or grant is persisted. */
internal class LocalReferences(private val root: File) {
    private val store = VerificationJobStore(root)
    private val queue = VerificationQueue(root)
    private val independent = AccurateRipEvidenceStore(root)

    /** Null means no applicable import was ever bound. Lost or invalid evidence is a veto. */
    fun accurateRipFor(lease: VerificationJobStore.Lease) = independent.check(lease)
    fun accurateRipFor(id: String): AccurateRipCheck? {
        val lease = store.acquire(id) ?: throw AccurateRipEvidenceException("AccurateRip 校验任务已过期或原始音频不可用。")
        return lease.use { accurateRipFor(it) }
    }
    data class Comparison(val text: String, val candidates: List<Ctdb.Entry>)
    // Bound to the immutable XML entry instances displayed by the local picker. A later
    // import invalidates the previous selection; no URI or recovery authority is stored.
    private var selection: Pair<String, Map<Ctdb.Entry, Int>>? = null
    fun offsetFor(id: String, entry: Ctdb.Entry) = selection?.takeIf { it.first == id }?.second?.get(entry)

    private fun read(input: InputStream, limit: Int, stop: VerificationCancellation): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            stop.checkActive()
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
            if (n < 0) break
            require(n > 0 && n <= limit - out.size())
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    fun compare(id: String, database: VerificationDatabase, input: InputStream, stop: VerificationCancellation): Comparison {
        val data = read(input, if (database == VerificationDatabase.CTDB) 262144 else 925696, stop)
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            val capture = requireNotNull(CaptureManifest.parse(lease))
            val layout = capture.layout
            val sources = lease.tracks.associate { it.track.number to it.pcm }
            val candidates = linkedMapOf<Ctdb.Entry, Int>()
            val text = buildString {
                appendLine("本地文件比对 · $database · $id")
                appendLine("用户提供的参考记录，未验证来源。")
                if (database == VerificationDatabase.ACCURATE_RIP) {
                    require(capture.fields["ar"] == "true")
                    val pressings = requireNotNull(AccurateRip.parseDbar(layout, data))
                    val shift = capture.fields["offset"]?.toIntOrNull()
                    var comparable = shift != null && capture.fields["ctdb"] == "true" && capture.fields["failed"] == "0" &&
                        lease.selectedTracks.toSet() == layout.tracks.toSet() &&
                        pressings.any { row -> row.all { it.confidence > 0 } }
                    if (shift == null) appendLine("光驱偏移未知，未比对")
                    else for (track in lease.selectedTracks) {
                        val number = track.number
                        val sums = if (number in sources) AccurateRip.checksum(layout, number, sources,
                            VerificationOffset.Known(shift), stop) else null
                        if (sums == null) {
                            comparable = false
                            appendLine("轨 $number 覆盖不足")
                            continue
                        }
                        val records = pressings.mapIndexedNotNull { i, pressing ->
                            pressing[number - 1].takeIf { it.confidence > 0 }?.let { (i + 1) to it }
                        }
                        if (records.isEmpty()) appendLine("轨 $number 无有效参考")
                        val matches = records.filter { (_, ref) -> ref.checksum == sums.v1 || ref.checksum == sums.v2 }
                        if (records.isNotEmpty() && matches.isEmpty()) appendLine("轨 $number 不匹配（${records.size} 条参考）")
                        for ((index, ref) in matches.take(10)) {
                            val version = if (sums.v1 == sums.v2) "V1/V2" else if (sums.v1 == ref.checksum) "V1" else "V2"
                            appendLine("轨 $number · 记录 $index · $version 匹配，置信度 ${ref.confidence}，偏移 $shift 帧")
                        }
                        if (matches.size > 10) appendLine("另有 ${matches.size - 10} 条匹配")
                    }
                    stop.checkActive()
                    try {
                        independent.remember(lease, data, comparable)?.let { appendLine(it) }
                    } catch (e: AccurateRipEvidenceException) { appendLine(e.message) }
                } else {
                    require(capture.fields["ctdb"] == "true")
                    val entries = LocalVerification.byRecordId(requireNotNull(Ctdb.parseResponse(
                        data.decodeToString(throwOnInvalidSequence = true), layout)))
                    val total = entries.takeIf { list -> list.all { it.recordId != null } }?.sumOf { it.confidence.toLong() }
                    val eligible = VerificationEligibility(layout, lease.selectedTracks.map { it.number }.toSet(), sources.keys, false)
                    val allowRepair = capture.fields["failed"] == "0"
                    val comparison = if (eligible.discBlock != null || entries.isEmpty()) null else
                        Ctdb.compareManual(layout, sources, stop, entries, allowRepair)
                    when {
                        eligible.discBlock != null -> appendLine("整盘覆盖不足")
                        entries.isEmpty() -> appendLine("文件中无参考记录")
                        comparison == null -> appendLine("整盘覆盖不足")
                        else -> {
                            val batch = comparison.localization
                            val canRepair = allowRepair && comparison.matches.isEmpty() && batch.limitation == null
                            for (entry in entries) {
                                stop.checkActive()
                                val matched = comparison.matches[entry.crc32]
                                val verdict = when {
                                    !entry.checksumSupported -> entry.profileNote
                                    matched == null -> "不匹配"
                                    matched.count == 1 -> "匹配，偏移 ${matched.uniqueOffset} 帧"
                                    else -> "匹配，偏移不唯一"
                                }
                                entry.recordId?.let { append("记录 $it · ") }
                                append("${entry.crc32.toString(16).padStart(8, '0')} $verdict，置信度 ${entry.confidence}")
                                total?.let { append("/$it") }
                                if (entry.checksumSupported) entry.profileNote?.let { append(" · $it") }
                                appendLine()
                                if (!canRepair || entry.confidence < 2) continue
                                val offset = if (entry.allowsRawManual) 0 else batch.offsets[entry.recordId] ?: continue
                                candidates[entry] = offset
                            }
                            batch.limitation?.let { appendLine(it) }
                        }
                    }
                }
                append("不改变原始抓轨质量；未提交。")
            }
            queue.record(id, text, stop)
            if (database == VerificationDatabase.CTDB) selection = id to candidates
            Comparison(text, candidates.keys.toList())
        }
    }

    fun repair(id: String, candidate: Ctdb.Entry, input: InputStream, confirmed: Boolean, format: RepairFormat,
               publisher: RepairCopyPublisher, gate: RipCommitGate): String {
        require(confirmed && candidate.confidence >= 2)
        val stop = VerificationCancellation(gate::isCancelled)
        val syndrome = read(input, CtdbRecovery.SYNDROME_BYTES, stop)
        require(syndrome.size == CtdbRecovery.SYNDROME_BYTES)
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            val capture = requireNotNull(CaptureManifest.parse(lease))
            val offset = requireNotNull(offsetFor(id, candidate))
            val ar = try { accurateRipFor(lease) } catch (e: AccurateRipEvidenceException) {
                val report = "CTDB 修复副本 · $id\n${e.message}\n本次未发布副本。"
                queue.record(id, report, stop)
                return@use report
            }
            val evidence = candidate.evidence
            val result = if (candidate.allowsRawManual) publisher.recoverAndPublish(lease, capture.layout,
                candidate, syndrome, confirmed, root, format, gate, ar)
            else {
                requireNotNull(evidence)
                publisher.recoverAndPublish(lease, capture.layout, candidate, syndrome, confirmed, root, format,
                    gate, ar, offset, candidate.recordId, evidence.xmlStride, evidence.npar, evidence.locator, evidence.trackCrcs)
            }
            val report = buildString {
                appendLine("CTDB 修复副本 · $id")
                appendLine("本地参考 ${candidate.crc32.toString(16).padStart(8, '0')} · 置信度 ${candidate.confidence} · 偏移 ${offset.signed()}")
                appendLine(when {
                    result.cancelled -> "已取消"
                    result.failure != null || result.outputs.size != capture.layout.tracks.size -> "未完成全部发布"
                    else -> "CTDB 复验通过，已发布 $format 副本"
                })
                result.publicationHint?.let { appendLine(it) }
                if (ar != null) appendLine(if (result.outputs.isNotEmpty()) "AccurateRip 复验匹配" else "未确认 AccurateRip 复验结果")
                for ((number, output) in result.outputs) appendLine("轨 $number · ${output.uri ?: output.legacyFile}")
                append("原文件未改动；派生副本不是独立抓轨，未提交。")
            }
            // Publication is irreversible even if cancellation arrived after a previous track committed.
            queue.record(id, report) { false }
            report
        }
    }
}

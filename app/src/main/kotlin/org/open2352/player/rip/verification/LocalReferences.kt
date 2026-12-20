// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.*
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
        selection = null
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            if (!lease.canProcessIndependently()) return@use Comparison(VerificationJobStore.LEGACY_BLOCK, emptyList())
            val capture = requireNotNull(CaptureManifest.parse(lease))
            require(capture.fields["ctdb"] == "true")
            val data = read(input, 262144, stop)
            val layout = capture.layout
            val sources = lease.tracks.associate { it.track.number to it.pcm }
            val candidates = linkedMapOf<Ctdb.Entry, Int>()
            val entries = LocalVerification.byRecordId(requireNotNull(Ctdb.parseResponse(
                data.decodeToString(throwOnInvalidSequence = true), layout)))
            val total = entries.takeIf { list -> list.all { it.recordId != null } }?.sumOf { it.confidence.toLong() }
            val eligible = VerificationEligibility(layout, lease.selectedTracks.map { it.number }.toSet(), sources.keys, false)
            val allowRepair = capture.fields["failed"] == "0"
            val comparison = if (eligible.discBlock != null || entries.isEmpty()) null else
                Ctdb.compareManual(layout, sources, stop, entries, allowRepair)
            val text = buildString {
                appendLine("本地文件比对 · $database · $id")
                appendLine("用户提供的参考记录，未验证来源。")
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
                append("不改变原始抓轨质量；未提交。")
            }
            queue.record(id, text, stop)
            selection = id to candidates
            Comparison(text, candidates.keys.toList())
        }
    }

    fun repair(id: String, candidate: Ctdb.Entry, input: InputStream, confirmed: Boolean, format: RepairFormat,
               publisher: RepairCopyPublisher, gate: RipCommitGate): String {
        require(confirmed && candidate.confidence >= 2)
        val stop = VerificationCancellation(gate::isCancelled)
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            if (!lease.canProcessIndependently()) return@use VerificationJobStore.LEGACY_BLOCK
            val capture = requireNotNull(CaptureManifest.parse(lease))
            val offset = requireNotNull(offsetFor(id, candidate))
            val syndrome = read(input, CtdbRecovery.SYNDROME_BYTES, stop)
            require(syndrome.size == CtdbRecovery.SYNDROME_BYTES)
            val evidence = candidate.evidence
            val result = if (candidate.allowsRawManual) publisher.recoverAndPublish(lease, capture.layout,
                candidate, syndrome, confirmed, root, format, gate)
            else {
                requireNotNull(evidence)
                publisher.recoverAndPublish(lease, capture.layout, candidate, syndrome, confirmed, root, format,
                    gate, offset, candidate.recordId, evidence.xmlStride, evidence.npar, evidence.locator, evidence.trackCrcs)
            }
            val report = buildString {
                appendLine("CTDB 修复副本 · $id")
                val checked = result.verification
                val target = (checked?.recordId ?: candidate.recordId)?.let { "目标记录 $it" } ?: "未提供记录 ID"
                appendLine("本地参考 ${candidate.crc32.toString(16).padStart(8, '0')} · $target · " +
                    "置信度 ${candidate.confidence} · 偏移 ${(checked?.offsetFrames ?: offset).signed()} 样本帧")
                appendLine(when {
                    result.cancelled -> "已取消"
                    checked == null -> "CTDB 未完成复验，未发布副本"
                    result.failure != null || result.outputs.size != capture.layout.tracks.size -> "未完成全部发布"
                    else -> "CTDB 复验通过，已发布 $format 副本"
                })
                if (checked != null) append(LocalVerification.repairDetails(checked))
                result.publicationHint?.let { appendLine(it) }
                for ((number, output) in result.outputs) appendLine("轨 $number · ${output.uri ?: output.legacyFile}")
                append("原文件未改动；派生副本不是独立抓轨，未提交。")
            }
            // Publication is irreversible even if cancellation arrived after a previous track committed.
            queue.record(id, report) { false }
            report
        }
    }
}

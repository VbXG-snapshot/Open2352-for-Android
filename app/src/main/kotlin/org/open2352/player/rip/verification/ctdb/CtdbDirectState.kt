// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.digestHex

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).digestHex()

/** Small private records, never parsed as part of the capture v1 manifest. */
internal fun File.writeDirectRecord(payload: String) {
    val bytes = "$payload;${digest(payload)}".toByteArray()
    require(bytes.size <= 512)
    val part = File(parentFile, "$name.part")
    try {
        part.outputStream().use { it.write(bytes); it.fd.sync() }
        check(part.renameTo(this))
    } finally { part.delete() }
}

internal fun File.readDirectRecord(): List<String>? = try {
    inputStream().use { stream ->
        val size = stream.channel.size()
        require(size in 66..512L)
        val bytes = ByteArray(size.toInt())
        DataInputStream(stream).readFully(bytes)
        require(stream.read() == -1)
        val text = bytes.toString(Charsets.UTF_8)
        val payload = text.substringBeforeLast(';')
        require(text.substringAfterLast(';') == digest(payload))
        payload.split(';')
    }
} catch (_: Exception) { null }

internal enum class CtdbQueryStatus(val description: String) {
    PENDING("查询中"), FOUND("已找到参考记录，待抓轨后比对"), NOT_LISTED("本镜像无对应参考"),
    PARTIAL_FOUND("已找到参考，范围未确认，待抓轨后比对"), PARTIAL_EMPTY("本镜像暂无对应参考，范围未确认"),
    FAILED("预查失败，抓轨后将按授权重试"), NETWORK("网络失败"), TLS("TLS 验证失败"),
    RATE_LIMITED("请求受限，请稍后重试"), PROTOCOL("协议错误或记录身份不符"), TOO_LARGE("响应过大"),
    SERVER("服务端错误"), BUSY("查询繁忙"), NOT_AUTHORIZED("查询未获准"), UNSUPPORTED("布局不受支持");

    companion object {
        fun from(response: Result<CtdbDirectLookup>) = response.fold({ lookup ->
            val empty = lookup.entries.isEmpty()
            when {
                lookup.snapshot?.complete == false -> if (empty) PARTIAL_EMPTY else PARTIAL_FOUND
                empty -> NOT_LISTED
                else -> FOUND
            }
        }, { failure ->
            val reason = (failure as? CtdbDirectException)?.kind
            entries.firstOrNull { it.name == reason?.name } ?: FAILED
        })
    }
}

/** Initial lookup state, not proof of a match or permission to download a recovery file. */
internal data class CtdbDirectStateV2(val jobId: String, val layoutDigest: String,
    val consentRevision: Long, val queryStatus: CtdbQueryStatus, val service: CtdbService) {
    private fun encode() = "2;$jobId;$layoutDigest;true;$consentRevision;$queryStatus;${service.id};${service.protocol}"

    companion object {
        private fun sidecar(root: File, id: String) = File(root, "verification-jobs/$id/ctdb-direct")

        /** Only a newly allocated, still pinned capture may receive this sidecar. Writing
         * before commit means the scheduler cannot observe a partially bound checkpoint. */
        fun bind(root: File, capture: VerificationJobStore.Capture, rawLayout: String,
                 access: CtdbDirectAccess, status: CtdbQueryStatus) {
            access.checkActive()
            val file = sidecar(root, capture.jobId)
            val dir = requireNotNull(file.parentFile)
            val entries = requireNotNull(dir.list())
            check("checkpoint" !in entries && file.name !in entries)
            file.writeDirectRecord(CtdbDirectStateV2(capture.jobId, digest(rawLayout), access.revision, status, access.service).encode())
        }

        fun read(root: File, lease: VerificationJobStore.Lease, service: CtdbService): CtdbDirectStateV2? {
            val capture = CaptureManifest.parse(lease) ?: return null
            if (capture.fields["ctdb"] != "true" || capture.fields["failed"] != "0" ||
                lease.expiresAtMillis <= System.currentTimeMillis() ||
                capture.layout.tracks != lease.selectedTracks || lease.tracks.map { it.track } != capture.layout.tracks ||
                capture.layout.tracks.first().beginLba != 0 || Ctdb.tocId(capture.layout) == null) return null
            val fields = sidecar(root, lease.jobId).readDirectRecord() ?: return null
            if (fields.size != 8 || fields[0] != "2" || fields[1] != lease.jobId || fields[3] != "true" ||
                fields[6] != service.id || fields[7] != service.protocol.toString() ||
                fields[2] != digest(capture.fields.getValue("layout"))) return null
            val revision = fields[4].toLongOrNull()?.takeIf { it > 0 && it.toString() == fields[4] } ?: return null
            val status = CtdbQueryStatus.entries.singleOrNull { it.name == fields[5] } ?: return null
            return CtdbDirectStateV2(lease.jobId, fields[2], revision, status, service)
        }
    }
}

/** One identity per proven media subscription, not per TOC string. Only the first
 * successfully bound capture can claim its response, even across UI detachment. */
internal class CtdbPrefetchSlot(val generation: Long?) {
    private data class Binding(val jobId: String, val layout: String)
    private val binding = AtomicReference<Binding?>()
    fun bind(jobId: String, layout: String) { binding.compareAndSet(null, Binding(jobId, layout)) }
    fun belongsTo(jobId: String) = binding.get()?.jobId == jobId
    fun matches(manifest: CaptureManifest) = manifest.fields["generation"] == generation.toString() &&
        binding.get()?.layout == manifest.fields["layout"]
}

/** Never retain the activity, a Drive, a mutable TOC, or a current-media permission here. */
internal class CtdbCaptureHandoff(private val consent: CtdbDirectConsent,
    private val revision: Long, private val layout: String, private val status: () -> CtdbQueryStatus,
    private val sessionProven: () -> Boolean, private val slot: CtdbPrefetchSlot) {
    fun bind(capture: VerificationJobStore.Capture, rawLayout: String) {
        if (!sessionProven() || rawLayout != layout) return
        val access = consent.access()?.takeIf { it.revision == revision } ?: return
        CtdbDirectStateV2.bind(consent.root(), capture, rawLayout, access, status())
        slot.bind(capture.jobId, rawLayout)
    }
}

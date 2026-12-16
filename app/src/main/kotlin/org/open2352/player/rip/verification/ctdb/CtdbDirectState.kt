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

internal enum class CtdbQueryStatus { PENDING, FOUND, NOT_LISTED, FAILED }

/** Initial lookup state, not proof of a match or permission to download a recovery file. */
internal data class CtdbDirectStateV1(val jobId: String, val layoutDigest: String,
    val directLookupOptIn: Boolean, val consentRevision: Long, val queryStatus: CtdbQueryStatus) {
    private fun encode() = "1;$jobId;$layoutDigest;$directLookupOptIn;$consentRevision;$queryStatus"

    companion object {
        private fun sidecar(root: File, id: String) = File(root, "verification-jobs/$id/ctdb-direct")

        /** Only a newly allocated, still pinned capture may receive this sidecar. Writing
         * before commit means the scheduler cannot observe a partially bound checkpoint. */
        fun bind(root: File, capture: VerificationJobStore.Capture, rawLayout: String,
                 revision: Long, status: CtdbQueryStatus) {
            val file = sidecar(root, capture.jobId)
            val dir = requireNotNull(file.parentFile)
            val entries = requireNotNull(dir.list())
            check("checkpoint" !in entries && file.name !in entries)
            file.writeDirectRecord(CtdbDirectStateV1(capture.jobId, digest(rawLayout), true, revision, status).encode())
        }

        fun read(root: File, lease: VerificationJobStore.Lease): CtdbDirectStateV1? {
            val capture = CaptureManifest.parse(lease) ?: return null
            if (capture.fields["ctdb"] != "true" || capture.fields["failed"] != "0" ||
                lease.expiresAtMillis <= System.currentTimeMillis() ||
                capture.layout.tracks != lease.selectedTracks || lease.tracks.map { it.track } != capture.layout.tracks ||
                capture.layout.tracks.first().beginLba != 0 || Ctdb.tocId(capture.layout) == null) return null
            val fields = sidecar(root, lease.jobId).readDirectRecord() ?: return null
            if (fields.size != 6 || fields[0] != "1" || fields[1] != lease.jobId || fields[3] != "true" ||
                fields[2] != digest(capture.fields.getValue("layout"))) return null
            val revision = fields[4].toLongOrNull()?.takeIf { it > 0 && it.toString() == fields[4] } ?: return null
            val status = CtdbQueryStatus.entries.singleOrNull { it.name == fields[5] } ?: return null
            return CtdbDirectStateV1(lease.jobId, fields[2], true, revision, status)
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
        if (!sessionProven() || rawLayout != layout || consent.access()?.revision != revision) return
        CtdbDirectStateV1.bind(consent.root(), capture, rawLayout, revision, status())
        slot.bind(capture.jobId, rawLayout)
    }
}

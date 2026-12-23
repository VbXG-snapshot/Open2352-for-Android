// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairFormat

/** Snapshot under the pinned capture. Its expiry and deletion are owned by the PCM store.
 * Progress and the user's exact choice are written together, never recovered from UI text.
 * One writer: VerificationJobs.worker. Never fall back to an older grant after corruption. */
internal class CtdbVerdictStore(private val root: File) {
    private fun directory(id: String): File {
        require(VerificationQueue.validId(id))
        return File(root, "verification-jobs/$id")
    }

    private fun snapshots(dir: File) = dir.listFiles().orEmpty().filter {
        it.name.startsWith("ctdb-result-") && it.name.substringAfterLast('-').toLongOrNull() != null
    }.sortedByDescending { it.name.substringAfterLast('-').toLong() }

    fun exists(id: String) = snapshots(directory(id)).isNotEmpty()

    fun save(state: CtdbVerdict) {
        val dir = directory(state.jobId)
        val old = snapshots(dir)
        val last = old.firstOrNull()?.name?.substringAfterLast('-')?.toLong() ?: 0L
        check(last in 0 until Long.MAX_VALUE)
        val destination = File(dir, "ctdb-result-${last + 1}")
        val part = File(dir, "ctdb-result.part")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            with(state) {
                out.writeInt(2)
                out.writeUTF(jobId); out.writeUTF(version); out.writeLong(revision)
                out.writeUTF(captureDigest); out.writeLong(expiresAtMillis); out.writeLong(pcmBytes)
                out.writeUTF(status.name); out.writeUTF(failure?.name.orEmpty()); out.writeUTF(phase.name)
                out.writeLong(selectedId ?: 0L); out.writeUTF(format?.name.orEmpty())
                out.writeInt(records.size)
                for (record in records) {
                    val r = record.reference
                    out.writeLong(r.recordId); out.writeUTF(r.toc); out.writeUTF(r.entry.tocId)
                    out.writeLong(r.entry.crc32); out.writeInt(r.entry.confidence)
                    out.writeInt(r.xmlStride); out.writeInt(r.npar)
                    for (inline in listOf(r.locator, r.legacyParity)) {
                        out.writeInt(inline?.size ?: 0)
                        if (inline != null) out.write(inline)
                    }
                    out.writeUTF(r.hasParity.orEmpty())
                    out.writeInt(r.trackCrcs?.size ?: 0)
                    r.trackCrcs?.forEach(out::writeLong)
                    out.writeInt(record.matchCount); out.writeInt(record.matchOffset ?: Int.MIN_VALUE)
                    out.writeInt(record.repairOffset ?: Int.MIN_VALUE); out.writeInt(record.downloadBytes)
                }
                out.writeInt(outputs.size)
                for ((number, location) in outputs) { out.writeInt(number); out.writeUTF(location) }
                val text = details.toByteArray()
                out.writeInt(text.size); out.write(text)
                out.writeBoolean(service != null)
                if (service != null) {
                    out.writeUTF(service.origin.toASCIIString()); out.writeUTF(service.operator); out.writeInt(service.protocol)
                }
                out.writeBoolean(snapshot != null)
                if (snapshot != null) { out.writeUTF(snapshot.version); out.writeBoolean(snapshot.complete) }
            }
        }
        check(bytes.size() <= MAX_BYTES)
        val payload = bytes.toByteArray()
        try {
            part.outputStream().use {
                it.write(payload)
                it.write(MessageDigest.getInstance("SHA-256").digest(payload))
                it.fd.sync()
            }
            if (!part.renameTo(destination)) throw IOException("Cannot commit CTDB result")
            old.forEach { it.delete() }
        } finally { part.delete() }
    }

    fun read(id: String): CtdbVerdict? {
        val file = snapshots(directory(id)).firstOrNull() ?: return null
        return try {
            val payload = file.inputStream().use { stream ->
                val length = stream.channel.size()
                require(length in 33..MAX_BYTES + 32L)
                val input = DataInputStream(stream)
                val bytes = ByteArray(length.toInt() - 32).also(input::readFully)
                require(MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(ByteArray(32).also(input::readFully)))
                require(input.read() == -1)
                bytes
            }
            decode(id, DataInputStream(payload.inputStream()))
        } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
    }

    private fun decode(id: String, input: DataInputStream): CtdbVerdict = with(input) {
        val schema = readInt()
        require(schema in 1..2 && readUTF() == id)
        val version = readUTF().also { require(VerificationQueue.validId(it)) }
        val revision = readLong().also { require(it > 0) }
        val digest = readUTF()
        val expiry = readLong()
        val size = readLong()
        val status = CtdbVerdict.Status.valueOf(readUTF())
        val failure = readUTF().ifEmpty { null }?.let { CtdbDirectException.Kind.valueOf(it) }
        val phase = CtdbVerdict.Phase.valueOf(readUTF())
        val selected = readLong().takeIf { it != 0L }
        val format = readUTF().ifEmpty { null }?.let { RepairFormat.valueOf(it) }
        fun count(max: Int) = readInt().also { require(it in 0..max) }
        fun inlineBytes() = count(CtdbDirectLimits.INLINE_BYTES).takeIf { it > 0 }?.let { ByteArray(it).also(input::readFully) }
        val records = List(count(CtdbDirectLimits.ENTRIES)) {
            val recordId = readLong().also { require(it > 0) }
            val toc = readUTF()
            val tocId = readUTF(); val crc = readLong(); val confidence = readInt()
            val stride = readInt(); val npar = readInt()
            val locator = inlineBytes(); val parity = inlineBytes()
            val location = readUTF().ifEmpty { null }
            val tracks = List(count(99)) { readLong() }.ifEmpty { null }
            val evidence = Ctdb.XmlEvidence(toc, stride, npar, locator, parity, location, tracks)
            val entry = Ctdb.Entry(tocId, crc, confidence, recordId, evidence)
            val ref = CtdbDirectEntry(entry, recordId, stride, npar, locator, location, tracks, toc, parity)
            CtdbVerdict.Record(ref, count(2 * CtdbWindow.STRIDE_FRAMES + 1), readInt().takeUnless { it == Int.MIN_VALUE },
                readInt().takeUnless { it == Int.MIN_VALUE }, count(CtdbDirectLimits.DOWNLOAD_BYTES))
        }
        require(records.distinctBy { it.reference.recordId }.size == records.size)
        val outputs = List(count(99)) { readInt() to readUTF() }.toMap()
        val details = ByteArray(count(MAX_BYTES)).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
        // v1 remains displayable, but has no service identity and cannot authorize a retry.
        val service = if (schema == 2 && readBoolean()) CtdbService(java.net.URI.create(readUTF()), readUTF(), readInt()) else null
        val snapshot = if (schema == 2 && readBoolean()) CtdbSnapshot(readUTF(), readBoolean()) else null
        require(snapshot == null || service?.readOnlyMirror == true)
        if (service?.testService == true) {
            require(snapshot?.complete != true && (records.isEmpty() || snapshot != null))
            require(status != CtdbVerdict.Status.MISMATCHED && status != CtdbVerdict.Status.NOT_LISTED)
            require(phase == CtdbVerdict.Phase.COMPARED && selected == null && outputs.isEmpty())
            require(records.none { it.downloadBytes != 0 || it.repairOffset != null })
        }
        require(available() == 0 && (selected == null) == (format == null))
        CtdbVerdict(id, revision, digest, expiry, size, status, records, failure, phase, selected, format, outputs, details,
            version, service, snapshot)
    }

    private companion object { const val MAX_BYTES = 3 * 1024 * 1024 }
}

// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.publication.RepairPublicationJournal
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

// File.exists/isFile/length conflate I/O errors with absence. Only a successful
// directory listing establishes absence; stream and enumeration errors must escape.
internal fun File.containsEntry(name: String): Boolean =
    name in (list() ?: throw IOException("Cannot enumerate verification directory"))

internal fun File.entriesOrAbsent(): List<File> = listFiles()?.toList() ?: when {
    parentFile?.containsEntry(name) == false -> emptyList()
    else -> throw IOException("Cannot enumerate verification storage")
}

/** Pass Context.noBackupFilesDir. All disk work belongs on workers, never the UI thread.
 * The app's single process shares pins across store instances; process death releases pins,
 * not checkpoints. A checkpoint never contains a path to an owned file supplied by a caller.
 */
class VerificationJobStore(
    noBackupFilesDir: File,
    private val maxBytes: Long = 3L * 1024 * 1024 * 1024,
    private val availableBytes: () -> Long = { noBackupFilesDir.usableSpace }
) {
    private val root = File(noBackupFilesDir, "verification-jobs").canonicalFile

    companion object {
        private val pins = mutableMapOf<File, Int>()
        private val reservations = mutableMapOf<File, Long>()
        private val deleting = mutableSetOf<File>()
        private val idPattern = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        private const val CHECKPOINT = "checkpoint"
        private const val MAX_MANIFEST = 2 * 1024 * 1024
        private const val VERSION = 1
        // Only the envelope changes: v2 requires a SHA-256 commitment after the last track.
        private const val BOUND_VERSION = 2
        private const val BINDING_BYTES = 32
        private const val INDEPENDENT_REQUIRED = "independent-verification-required"
        internal const val LEGACY_BLOCK = "旧任务绑定了当前版本无法复验的独立证据，不能继续修复。原文件未改动，请重新抓轨。"
        private const val RETENTION_MS = 24 * 60 * 60 * 1000L
        private val neverCancelled = VerificationCancellation { false }
    }

    private fun jobs() = root.entriesOrAbsent().filter { idPattern.matches(it.name) }

    private fun requireSpace(bytes: Long) {
        if (bytes > availableBytes()) throw IOException("Insufficient private storage for verification")
    }

    // A writer reserves the full selected PCM up front, not just the current batch. Once
    // committed its measured size replaces the reservation. Calls hold the pins monitor.
    private fun checkQuota(extra: Long) {
        var remaining = maxBytes
        fun charge(bytes: Long) {
            if (bytes > remaining) throw IOException("Verification storage quota exceeded")
            remaining -= bytes
        }
        charge(extra)
        for (dir in jobs()) {
            val reserved = reservations[dir]
            if (reserved != null) charge(reserved) else {
                for (file in dir.listFiles() ?: throw IOException("Cannot measure job")) charge(file.length())
            }
        }
    }

    fun begin(selectedTracks: Collection<VerificationTrack>,
              cancellation: VerificationCancellation = neverCancelled,
              expiresAtMillis: Long = System.currentTimeMillis() + RETENTION_MS,
              otherVolumeBytes: Long = 0L): Capture {
        cancellation.checkActive()
        val selected = selectedTracks.toList()
        validateSelection(selected)
        require(expiresAtMillis > System.currentTimeMillis())
        val bytes = selected.sumOf { it.pcmBytes }
        val peak = PcmArtifact.peakBytes(bytes, 0, 0, otherVolumeBytes)
        val dir = File(root, UUID.randomUUID().toString())
        synchronized(pins) {
            if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create verification storage")
            checkQuota(bytes)
            requireSpace(peak)
            if (!dir.mkdir()) throw IOException("Cannot create verification job")
            reservations[dir] = bytes
            pins[dir] = 1
        }
        return Capture(dir, selected, cancellation, expiresAtMillis, otherVolumeBytes)
    }

    /** Single worker. Close in finally; discardTrack on local rejection. Metadata supplies
     * media generation, layout snapshot, mode, failed-track evidence and original/derived links.
     */
    inner class Capture internal constructor(
        private val dir: File, private val selected: List<VerificationTrack>,
        private val cancellation: VerificationCancellation, private val expires: Long,
        private val extraBytes: Long
    ) : Closeable {
        val jobId: String = dir.name
        private val ready = mutableListOf<StoredTrack>()
        private var pending: PendingPcm? = null
        private var closed = false

        private fun active() {
            check(!closed)
            cancellation.checkActive()
        }

        fun beginTrack(trackNumber: Int) {
            active()
            check(pending == null && ready.none { it.track.number == trackNumber })
            val track = requireNotNull(selected.singleOrNull { it.number == trackNumber })
            pending = PendingPcm(dir, track)
        }

        fun write(pcm: ByteArray) {
            try {
                active()
                requireSpace(PcmArtifact.peakBytes(pcm.size.toLong(), 0, 0, extraBytes))
                checkNotNull(pending).write(pcm)
            } catch (failure: Exception) {
                discardTrack()
                throw failure
            }
        }

        fun published(output: String, quality: String) {
            try {
                active()
                ready += checkNotNull(pending).publish(output, quality)
            } finally {
                discardTrack()
            }
        }

        fun discardTrack() {
            val previous = pending
            pending = null
            previous?.close()
        }

        fun commit(metadata: String): String {
            active()
            check(pending == null && ready.isNotEmpty())
            // SHA-256 was computed while writing. Recheck sizes before handoff; full
            // rehashing happens on acquisition, outside the drive worker's lifetime.
            if (ready.any { File(dir, "${it.track.number}.pcm").length() != it.length }) {
                throw IOException("PCM length changed before checkpoint")
            }
            val manifest = encode(Job(jobId, expires, metadata, selected, ready))
            val temp = File(dir, "checkpoint.part")
            synchronized(pins) {
                checkQuota(manifest.size.toLong())
                reservations[dir] = reservations.getValue(dir) + manifest.size
            }
            requireSpace(manifest.size.toLong())
            temp.outputStream().use { stream ->
                stream.write(manifest)
                stream.fd.sync()
            }
            active()
            check(expires > System.currentTimeMillis())
            if (!temp.renameTo(File(dir, CHECKPOINT))) throw IOException("Cannot commit verification job")
            closed = true
            release(dir)
            return jobId
        }

        override fun close() {
            if (closed) return
            closed = true
            try { discardTrack() } finally {
                try { dir.deleteRecursively() } finally { release(dir) }
            }
        }
    }

    internal data class Job(val jobId: String, val expiresAtMillis: Long, val metadata: String,
                            val selected: List<VerificationTrack>, val ready: List<StoredTrack>,
                            val legacyBound: Boolean = false)

    /** Close all streams before releasing this lease. */
    inner class Lease internal constructor(private val dir: File, private val job: Job) : Closeable {
        private var closed = false
        val jobId = job.jobId
        val metadata = job.metadata
        val selectedTracks = job.selected
        val expiresAtMillis = job.expiresAtMillis
        val tracks = job.ready.map { item ->
            PcmArtifact(item.track, item.length, item.sha256, item.output, item.quality, CompletedPcmAccess {
                synchronized(pins) {
                    check(!closed)
                    File(dir, "${item.track.number}.pcm").inputStream()
                }
            })
        }

        // Never downgrade a pinned lease, even if its checkpoint is replaced.
        private var blocked = job.legacyBound

        @Synchronized internal fun canProcessIndependently(): Boolean {
            check(!closed)
            if (blocked || expiresAtMillis <= System.currentTimeMillis()) return false
            blocked = try {
                readCheckpoint(dir) != job
            } catch (_: IllegalArgumentException) { true }
              catch (_: IOException) { true }
            return !blocked
        }

        @Synchronized override fun close() = synchronized(pins) {
            if (!closed) {
                closed = true
                release(dir)
            }
        }
    }

    private fun release(dir: File) = synchronized(pins) {
        val remaining = pins.getValue(dir) - 1
        if (remaining == 0) {
            pins.remove(dir)
            reservations.remove(dir)
        } else pins[dir] = remaining
    }

    fun acquire(jobId: String, cancellation: VerificationCancellation = neverCancelled): Lease? {
        if (!idPattern.matches(jobId)) return null
        val dir = File(root, jobId)
        synchronized(pins) {
            if (dir in reservations || dir in deleting || dir !in jobs()) return null
            pins[dir] = (pins[dir] ?: 0) + 1
        }
        var leased = false
        try {
            val job = validated(dir, System.currentTimeMillis(), cancellation) ?: return null
            return Lease(dir, job).also { leased = true }
        } finally {
            if (!leased) release(dir)
        }
    }

    fun restore(cancellation: VerificationCancellation = neverCancelled): List<String> =
        jobs().mapNotNull { dir -> acquire(dir.name, cancellation)?.use { it.jobId } }

    fun delete(jobId: String): Boolean {
        if (!idPattern.matches(jobId)) return false
        val dir = File(root, jobId)
        synchronized(pins) {
            if (dir in pins) return false
            pins[dir] = 1
        }
        return try {
            dir !in jobs() || deletePinned(dir)
        } catch (_: IOException) { false } finally { release(dir) }
    }

    // Upgrade the sweep/manual pin only if no lease arrived during validation.
    // Never acquire the journal lock or access public storage under the pins monitor.
    private fun deletePinned(dir: File): Boolean {
        synchronized(pins) {
            if (pins[dir] != 1) return false
            deleting.add(dir)
        }
        return try {
            if (!RepairPublicationJournal.reconcileBeforeDeletion(dir)) return false
            synchronized(pins) { dir.deleteRecursively() }
        } catch (_: SecurityException) { false } finally {
            synchronized(pins) { deleting.remove(dir) }
        }
    }

    /** False requests a retry for an unreadable job or failed deletion. Pinned jobs are skipped. */
    fun cleanup(nowMillis: Long = System.currentTimeMillis(),
                verifyPcm: Boolean = true,
                cancellation: VerificationCancellation = neverCancelled): Map<String, Boolean> {
        return sweep(nowMillis, verifyPcm, cancellation) {}
    }

    internal fun sweep(nowMillis: Long, verifyPcm: Boolean, cancellation: VerificationCancellation,
                       onExpiry: (Long) -> Unit): Map<String, Boolean> {
        val results = mutableMapOf<String, Boolean>()
        for (dir in jobs()) {
            cancellation.checkActive()
            val pinned = synchronized(pins) {
                if (dir in pins) false else { pins[dir] = 1; true }
            }
            if (!pinned) {
                onExpiry(nowMillis + 60_000L)
                continue
            }
            try {
                val job = validated(dir, nowMillis, cancellation, verifyPcm)
                if (job != null) onExpiry(job.expiresAtMillis)
                else results[dir.name] = deletePinned(dir)
            } catch (_: IOException) {
                results[dir.name] = false
            } finally { release(dir) }
        }
        return results
    }

    /** A historical v1 preference by itself is not evidence. Once any binding is seen,
     * leave a separate, presence-only veto until the whole private job is reclaimed.
     * A torn marker is still a veto. Never rewrite or remove the original checkpoint. */
    private fun readCheckpoint(dir: File, validateAt: Long? = null): Job? {
        val checkpoint = File(dir, CHECKPOINT)
        if (dir.canonicalFile != dir || checkpoint.canonicalFile != checkpoint)
            throw IOException("Invalid verification checkpoint path")
        val job = decode(checkpoint)
        // Only an owned checkpoint can establish expiry, even when no space remains for a veto.
        // A pinned lease instead rechecks all binding evidence against its original snapshot.
        if (validateAt != null) {
            if (job.jobId != dir.name) throw IOException("Verification checkpoint belongs to another job")
            if (job.expiresAtMillis <= validateAt) return null
        }
        val files = dir.list() ?: throw IOException("Cannot inspect verification binding")
        if (INDEPENDENT_REQUIRED !in files) {
            if (!job.legacyBound && files.none { it.startsWith("ar-") }) return job
            val veto = File(dir, INDEPENDENT_REQUIRED)
            if (veto.createNewFile()) {
                // The entry itself is the entire record. Sync its parent on Android.
                if (System.getProperty("java.vm.name") == "Dalvik") try {
                    val fd = android.system.Os.open(dir.path, android.system.OsConstants.O_RDONLY, 0)
                    try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
                } catch (e: android.system.ErrnoException) { throw IOException("Cannot persist verification veto", e) }
            }
        }
        return job.copy(legacyBound = true)
    }

    private fun validated(dir: File, now: Long, cancellation: VerificationCancellation,
                          verifyPcm: Boolean = true): Job? {
        cancellation.checkActive()
        return try {
            if (!dir.containsEntry(CHECKPOINT)) return null
            val job = readCheckpoint(dir, now) ?: return null
            job.takeIf { !verifyPcm || it.ready.all { track -> track.valid(dir, cancellation) } }
        } catch (_: IllegalArgumentException) { null }
    }

    private fun validateSelection(tracks: List<VerificationTrack>) {
        require(tracks.size in 1..99 && tracks.distinctBy { it.number }.size == tracks.size)
        require(tracks.all { it.audio && it.number in 1..99 && it.beginLba >= 0 && it.endLbaExclusive > it.beginLba })
        require(tracks.sortedBy { it.number }.zipWithNext().all { (a, b) -> a.endLbaExclusive <= b.beginLba })
    }

    // Versioned, length-delimited UTF-8 plus a checksum of the entire manifest, including
    // identity and coverage. Never allocate from an unbounded on-disk size or count.
    private fun encode(job: Job): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun text(value: String) {
                require(value.length <= MAX_MANIFEST)
                val field = value.toByteArray()
                require(bytes.size() + 4 + field.size <= MAX_MANIFEST - 32)
                out.writeInt(field.size)
                out.write(field)
            }
            require(!job.legacyBound)
            out.writeInt(VERSION)
            text(job.jobId)
            out.writeLong(job.expiresAtMillis)
            text(job.metadata)
            out.writeInt(job.selected.size)
            for (track in job.selected) {
                out.writeInt(track.number)
                out.writeInt(track.beginLba)
                out.writeInt(track.endLbaExclusive)
            }
            out.writeInt(job.ready.size)
            for (item in job.ready) {
                out.writeInt(item.track.number)
                out.writeLong(item.length)
                text(item.sha256)
                text(item.output)
                text(item.quality)
            }
            out.write(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
        }
        return bytes.toByteArray()
    }

    private fun decode(file: File): Job {
        val expected = ByteArray(32)
        val content = file.inputStream().use { stream ->
            val length = stream.channel.size()
            require(length in 33L..MAX_MANIFEST.toLong())
            val input = DataInputStream(stream)
            val bytes = ByteArray(length.toInt() - 32)
            input.readFully(bytes)
            input.readFully(expected)
            require(input.read() == -1)
            bytes
        }
        require(MessageDigest.getInstance("SHA-256").digest(content).contentEquals(expected))
        // EOF while parsing the in-memory payload is structural, unlike disk read failures.
        return try { parse(content) } catch (e: java.io.EOFException) { throw IllegalArgumentException(e) }
    }

    private fun parse(content: ByteArray): Job {
        val input = DataInputStream(content.inputStream())
        fun text(): String {
            val length = input.readInt()
            require(length in 0..input.available())
            return String(ByteArray(length).also { input.readFully(it) }, Charsets.UTF_8)
        }
        val version = input.readInt()
        require(version == VERSION || version == BOUND_VERSION)
        val id = text()
        val expires = input.readLong()
        val metadata = text()
        val selected = List(input.readInt().also { require(it in 1..99) }) {
            VerificationTrack(input.readInt(), input.readInt(), input.readInt(), true)
        }
        validateSelection(selected)
        val ready = List(input.readInt().also { require(it in 1..selected.size) }) {
            val number = input.readInt()
            val track = requireNotNull(selected.singleOrNull { it.number == number })
            StoredTrack(track, input.readLong(), text(), text(), text())
        }
        val bound = version == BOUND_VERSION
        require(ready.distinctBy { it.track.number }.size == ready.size)
        // The verified envelope includes the opaque commitment. Never interpret or strip it.
        require(input.available() == if (bound) BINDING_BYTES else 0)
        return Job(id, expires, metadata, selected, ready, bound)
    }
}

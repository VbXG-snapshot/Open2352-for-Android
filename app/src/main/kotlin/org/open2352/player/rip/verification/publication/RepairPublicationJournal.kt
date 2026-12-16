// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.publication

import android.net.Uri
import android.os.Environment
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.RipTrackOutput
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.containsEntry
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.entriesOrAbsent

/** One writer per pinned capture, in the same single app process as VerificationJobStore.
 * Only transient files are swept. Intents and receipts live until the capture expires.
 * Neither is consent: the publisher revalidates the whole repair before reading them. */
internal class RepairPublicationJournal private constructor(
    private val job: File, private val binding: String, private val format: RepairFormat,
    private val detached: Boolean, private val tracks: Set<Int>, private val expiresAtMillis: Long
) : Closeable {
    val stage = File(job, STAGE)
    private val verifiedReceipts = mutableSetOf<Int>()

    companion object {
        private const val DETACHED = "repair-job-"
        private const val STAGE = "repair-pcm"
        private const val OWNER = ".owner"
        private const val MAX_RECORD = 16384
        private val stagedFile = Regex("[1-9][0-9]?\\.(pcm|intent\\.part)|legacy\\.part")
        private const val LEGACY = "legacy"
        private const val STAGED_MEDIA = ".repair-pending"
        private val active = mutableSetOf<File>()
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun captureDirs(noBackupFilesDir: File): List<File> {
            val root = noBackupFilesDir.canonicalFile
            val jobs = File(root, "verification-jobs")
            if (jobs.canonicalFile != jobs) return emptyList()
            val detached = root.entriesOrAbsent().filter { it.name.startsWith(DETACHED) }
            return (jobs.entriesOrAbsent() + detached).filter { job ->
                val id = job.name.removePrefix(DETACHED)
                id.length == 36 && runCatching { UUID.fromString(id).toString() }.getOrNull() == id &&
                    job.isDirectory && job.canonicalFile == job
            }
        }

        /** Worker-only startup hook. Pass Context.noBackupFilesDir, even if there are no
         * pending verifications. A failed cleanup throws IOException so it can be retried. */
        fun sweep(noBackupFilesDir: File) {
            for (job in captureDirs(noBackupFilesDir)) {
                synchronized(active) { if (job !in active) cleanStage(job) }
            }
        }

        // The store holds an exclusive deletion pin, not its pins monitor. A skipped
        // cleanup (e.g. unreadable owner, malformed reservation) is not proof of absence.
        fun reconcileBeforeDeletion(job: File): Boolean = synchronized(active) {
            if (job in active || job.canonicalFile != job) return false
            if (!job.containsEntry(STAGE)) return true
            val stage = File(job, STAGE)
            if (stage.canonicalFile != stage) return false
            cleanStage(job)
            !job.containsEntry(STAGE) || !stage.containsEntry(LEGACY)
        }

        // A reservation only vetoes deletion. It must never authorize publication.
        // The capture journal outlives rip-staging and must also protect pre-upgrade intents.
        fun reservedMedia(root: File): Set<Uri> {
            val reserved = mutableSetOf<Uri>()
            for (job in captureDirs(root)) {
                for (file in job.listFiles() ?: throw IOException("Cannot enumerate repair progress")) {
                    if (file.name.startsWith("repair-") && file.extension in setOf("intent", "done"))
                        readRecord(file).uri?.let(reserved::add)
                }
            }
            return reserved
        }

        /** An injected scratch/store root need not be Context.noBackupFilesDir.
         * The staging copy can veto deletion, never authorize publication. */
        fun stagedMedia(directory: File): Uri? {
            if (!directory.containsEntry(STAGED_MEDIA)) return null
            return readRecord(File(directory, STAGED_MEDIA)).uri
                ?: throw IOException("Invalid repair reservation")
        }

        private data class Record(val binding: String, val number: Int, val location: String,
                                  val uri: Uri?, val length: Long, val digest: ByteArray)

        private fun readRecord(record: File): Record {
            require(record.canonicalFile == record && record.isFile)
            val bytes = record.inputStream().use { stream ->
                val size = stream.channel.size()
                require(size in 33L..MAX_RECORD.toLong())
                val input = DataInputStream(stream)
                val body = ByteArray(size.toInt() - 32).also { input.readFully(it) }
                val checksum = ByteArray(32).also { input.readFully(it) }
                require(input.read() == -1 && checksum.contentEquals(sha(body)))
                body
            }
            val input = DataInputStream(bytes.inputStream())
            require(input.readInt() == 1)
            val result = Record(input.readUTF(), input.readInt(), input.readUTF(),
                input.readUTF().takeIf { it.isNotEmpty() }?.let(Uri::parse), input.readLong(),
                ByteArray(32).also { input.readFully(it) })
            require(input.read() == -1 && result.length > 0)
            return result
        }

        // Never recursively remove a directory discovered by scanning. A missing or
        // mismatched marker, symlink or unexpected file is not an ownership proof.
        private fun cleanStage(job: File) {
            val dir = File(job, STAGE)
            if (!dir.isDirectory || dir.canonicalFile != dir) return
            val marker = File(dir, OWNER)
            if (!marker.isFile || marker.canonicalFile != marker || marker.length() > 36L) return
            val owner = marker.readText()
            val files = dir.listFiles() ?: throw IOException("Cannot enumerate staged repair")
            // The marker is the first write. A torn prefix can only be reclaimed
            // by itself, never as evidence that sibling files belong to this job.
            val id = job.name.removePrefix(DETACHED)
            if (owner != id && !(files.singleOrNull() == marker && id.startsWith(owner))) return
            for (file in files) {
                if (file.name == LEGACY && file.isFile && file.canonicalFile == file) cleanLegacy(file, id)
                if (stagedFile.matches(file.name) && file.isFile && file.canonicalFile == file && !file.delete())
                    throw IOException("Cannot remove staged repair")
            }
            if (dir.list()?.singleOrNull() == OWNER && (!marker.delete() || !dir.delete()))
                throw IOException("Cannot release staged repair")
        }

        // Reconstruct exactly one filename, never follow a path supplied by a public file.
        // The UUID binds the private reservation to the job even if an album is reused.
        private fun partName(id: String, nonce: UUID) = ".repair-$id-$nonce.part"

        private fun cleanLegacy(marker: File, id: String) {
            if (marker.length() !in 1L..MAX_RECORD.toLong()) return
            val lines = marker.readLines()
            if (lines.size != 4 || lines[0] != id ||
                lines[3] != sha(lines.take(3).joinToString("\n").toByteArray()).digestHex()) return
            val nonce = runCatching { UUID.fromString(lines[1]) }.getOrNull() ?: return
            val album = File(lines[2])
            val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                ?: throw IOException("Repair volume unavailable")
            val root = File(music.canonicalFile, "Open2352")
            if (album.parentFile != root || album.canonicalFile != album) return
            val part = File(album, partName(id, nonce))
            if (album.containsEntry(part.name)) {
                if (!part.isFile || part.canonicalFile != part) return
                if (!part.delete()) throw IOException("Cannot remove abandoned repair part")
            }
            if (!marker.delete()) throw IOException("Cannot release repair reservation")
        }

        fun open(scratch: File, lease: VerificationJobStore.Lease, candidate: Ctdb.Entry,
                 report: RepairVerification, matrix: ByteArray, format: RepairFormat): RepairPublicationJournal {
            val root = scratch.canonicalFile
            val jobs = File(root, "verification-jobs")
            // Older callers may provide a dedicated scratch directory separate from
            // the store. Keep their partial progress, but release it on full success.
            val detached = !root.containsEntry(jobs.name)
            val job = if (detached) File(root, "$DETACHED${lease.jobId}") else File(jobs, lease.jobId)
            if (job.canonicalFile != job || (!detached && !job.containsEntry("checkpoint")))
                throw IOException("Missing repair capture")
            val key = buildString {
                append("1:${lease.jobId}:${lease.expiresAtMillis}:${sha(lease.metadata.toByteArray()).digestHex()}")
                for (item in lease.tracks.sortedBy { it.track.number }) {
                    append(":${item.track.number}:${item.length}:${item.sha256}")
                }
                append(":${candidate.tocId}:${candidate.recordId}:${candidate.crc32}:${candidate.confidence}")
                append(":${report.recordId}:${report.offsetFrames}:${report.xmlStride}:${report.npar}:${format.name}")
                append(":${report.trackCrcs?.joinToString(",")}:${sha(matrix).digestHex()}")
                append(":${candidate.evidence?.hasParity?.let { sha(it.toByteArray()).digestHex() }}")
            }
            val journal = RepairPublicationJournal(job, sha(key.toByteArray()).digestHex(), format, detached,
                lease.tracks.map { it.track.number }.toSet(), lease.expiresAtMillis)
            synchronized(active) {
                if (!active.add(job)) throw IOException("Repair is already active")
            }
            try {
                if (detached && !job.isDirectory && !job.mkdir()) throw IOException("Cannot allocate repair job")
                cleanStage(job)
                val bytes = lease.tracks.sumOf { it.length }
                if (bytes > scratch.usableSpace / 3) throw IOException("Insufficient repair space")
                // A crash between mkdir and writing the marker (or between deleting
                // them) can leave an empty reserved directory. Never reuse a nonempty one.
                if (!journal.stage.mkdir() && (journal.stage.canonicalFile != journal.stage ||
                        journal.stage.list()?.isEmpty() != true)) throw IOException("Cannot allocate private repair directory")
                File(journal.stage, OWNER).outputStream().use { it.write(lease.jobId.toByteArray()); it.fd.sync() }
                return journal
            } catch (e: Throwable) {
                try { journal.close() } catch (cleanup: IOException) { e.addSuppressed(cleanup) }
                throw e
            }
        }
    }

    /** A same-volume link needs a public sibling. Journal its unguessable name
     * before creation, not once encoding finishes. Never use a glob for recovery. */
    fun reservePart(directory: File): File {
        val id = job.name.removePrefix(DETACHED)
        val nonce = UUID.randomUUID()
        val album = directory.canonicalFile
        val part = File(album, partName(id, nonce))
        val marker = File(stage, LEGACY)
        val temp = File(stage, "$LEGACY.part")
        val data = "$id\n$nonce\n${album.path}".toByteArray()
        require(data.size + 65 <= MAX_RECORD && '\n' !in album.path && '\r' !in album.path)
        if (album.containsEntry(part.name) || !temp.createNewFile()) throw IOException("Repair staging collision")
        temp.outputStream().use {
            it.write(data); it.write("\n${sha(data).digestHex()}".toByteArray()); it.fd.sync()
        }
        if (stage.containsEntry(LEGACY) || !temp.renameTo(marker)) throw IOException("Cannot reserve repair part")
        try {
            if (!part.createNewFile()) throw IOException("Repair staging collision")
        } catch (e: IOException) {
            marker.delete()
            throw e
        }
        return part
    }

    fun releasePart(part: File) {
        if (part.parentFile!!.containsEntry(part.name) &&
            (part.canonicalFile != part || !part.isFile || !part.delete())) throw IOException("Cannot release repair part")
        if (!File(stage, LEGACY).delete()) throw IOException("Cannot release repair reservation")
    }

    private fun intent(n: Int) = File(job, "repair-$n.intent")
    private fun receipt(n: Int) = File(job, "repair-$n.done")

    // Only this journal instance may undo its own just-prepared legacy intent.
    private var pendingLegacy: Pair<Int, ByteArray>? = null

    fun discardUnpublishedIntent(n: Int) {
        val pending = pendingLegacy ?: throw IOException("No current repair intent")
        val file = intent(n)
        if (pending.first != n || job.containsEntry(receipt(n).name) || file.canonicalFile != file ||
            file.length() != pending.second.size.toLong() || !file.readBytes().contentEquals(pending.second) ||
            !file.delete()) throw IOException("Cannot release unpublished repair intent")
        pendingLegacy = null
    }

    /** Sync the complete destination before link / IS_PENDING=0. Committing the
     * record afterwards is one same-directory rename, not another data allocation. */
    fun prepare(n: Int, encoded: File, cancel: VerificationCancellation): (RipTrackOutput) -> Unit {
        val length = encoded.length()
        val digest = encoded.inputStream().use { hash(it, length, cancel) }
        return { output ->
            val data = ByteArrayOutputStream()
            DataOutputStream(data).use {
                it.writeInt(1); it.writeUTF(binding); it.writeInt(n)
                it.writeUTF(output.displayLocation); it.writeUTF(output.uri?.toString().orEmpty())
                it.writeLong(length); it.write(digest)
            }
            val bytes = data.toByteArray()
            require(bytes.size + 32 <= MAX_RECORD)
            val part = File(stage, "$n.intent.part")
            if (!part.createNewFile()) throw IOException("Repair intent collision")
            try {
                val record = bytes + sha(bytes)
                fun syncTo(file: File) = file.outputStream().use { it.write(record); it.fd.sync() }
                syncTo(part)
                if (output.uri != null) syncTo(File(encoded.parentFile, STAGED_MEDIA))
                check(expiresAtMillis > System.currentTimeMillis()) { "Repair capture expired" }
                if (job.containsEntry(intent(n).name) || job.containsEntry(receipt(n).name) || !part.renameTo(intent(n)))
                    throw IOException("Cannot checkpoint repair intent")
                if (output.uri == null) pendingLegacy = n to record
            } finally { part.delete() }
        }
    }

    fun committed(n: Int) {
        if (job.containsEntry(receipt(n).name) || !intent(n).renameTo(receipt(n)))
            throw IOException("Cannot checkpoint published repair")
        pendingLegacy = null
        verifiedReceipts.add(n)
    }

    /** Never infer absence from File.exists(): a failed directory listing must block replay. */
    fun restore(outputs: MutableMap<Int, RipTrackOutput>, cancel: VerificationCancellation,
                gate: RipCommitGate, outputJob: () -> RipOutputJob) {
        val names = job.list()?.toSet() ?: throw IOException("Cannot enumerate repair journal")
        for (n in tracks.sorted()) {
            cancel.checkActive()
            val done = receipt(n).name in names
            val pending = intent(n).name in names
            if (!done && !pending) continue
            require(done != pending && outputs.size == n - 1) { "Inconsistent repair progress" }
            val record = readRecord(if (done) receipt(n) else intent(n))
            require(record.binding == binding && record.number == n) { "Different repair already started for this capture" }
            val name = "${n.toString().padStart(2, '0')}-repaired.${format.extension}"
            val file = if (record.uri == null) File(record.location, name) else null
            // Both records describe past state. A deleted or replaced output must
            // neither count towards success nor authorize another publication.
            fun verify(input: InputStream) {
                require(hash(input, record.length, cancel).contentEquals(record.digest)) { "Repair output changed" }
            }
            if (file != null) {
                require(file.isAbsolute && file.canonicalFile == file && file.isFile)
                file.inputStream().use(::verify)
            } else {
                outputJob().reconcileRepair(requireNotNull(record.uri), record.location, name,
                    pending, gate, expiresAtMillis, ::verify)
            }
            outputs[n] = RipTrackOutput(record.uri, file, record.location)
            if (pending) committed(n) else verifiedReceipts.add(n)
        }
    }

    private fun hash(input: InputStream, length: Long, cancel: VerificationCancellation): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var left = length
        while (left > 0) {
            cancel.checkActive()
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count <= 0) throw IOException("Truncated repair output")
            digest.update(buffer, 0, count)
            left -= count
        }
        require(input.read() == -1)
        return digest.digest()
    }

    override fun close() {
        try {
            cleanStage(job)
            if (detached && job.isDirectory) {
                if (verifiedReceipts == tracks) tracks.forEach { receipt(it).delete() }
                job.delete() // only if empty
            }
        } finally { synchronized(active) { active.remove(job) } }
    }
}

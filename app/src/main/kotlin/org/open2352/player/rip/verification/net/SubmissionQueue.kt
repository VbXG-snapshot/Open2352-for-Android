// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import java.io.File
import java.io.IOException

enum class SubmissionState { PENDING, UNCERTAIN, NOT_AUTHORIZED, CANCELLED }

/** Single app process, in noBackupFilesDir. No PCM, paths, grants or credentials on disk.
 * UNCERTAIN is a durable tombstone, never runnable without out-of-band reconciliation. */
class SubmissionQueue(noBackupFilesDir: File, private val capacity: Int = 256) {
    init { require(capacity in 1..256) }
    private val root = File(noBackupFilesDir, "verification-submissions")
    private companion object {
        val lock = Any()
        val keyPattern = Regex("[0-9a-f]{64}")
        val precedence = listOf(SubmissionState.NOT_AUTHORIZED, SubmissionState.UNCERTAIN,
            SubmissionState.CANCELLED, SubmissionState.PENDING)
    }
    private val store = VerificationJobStore(noBackupFilesDir)
    private data class Reference(val jobId: String, val database: VerificationDatabase, val key: String)
    private data class Entry(val ref: Reference?, val state: SubmissionState, val receipt: SubmissionReceipt? = null)

    private fun file(key: String, state: SubmissionState): File {
        require(keyPattern.matches(key))
        return File(root, if (state == SubmissionState.PENDING) key else "$key.$state")
    }
    private fun markers(): Map<String, List<String>> {
        if (!root.exists()) return emptyMap()
        // Count even orphaned or unknown markers. Only unpublished temporary files are ignored.
        return (root.list() ?: throw IOException("Cannot read submissions"))
            .filter { keyPattern.matches(it.substringBefore('.')) && it.substringAfter('.', "") != "part" }
            .groupBy { it.substringBefore('.') }
    }
    private fun save(op: Reference, state: SubmissionState, receipt: SubmissionReceipt? = null) {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create submission queue")
        // v3 stores a reference only. A checkpoint, even an intact one, cannot attest to quality.
        val fields = listOf("3", state.name, op.jobId, op.database.name, op.key) + listOfNotNull(receipt?.requestId)
        val content = fields.joinToString("\n")
        val temp = File(root, "${op.key}.part")
        try {
            temp.outputStream().use {
                it.write("$content\n${sha(content)}".toByteArray())
                it.fd.sync()
            }
            // Never replace a marker (including on Windows), or remove uncertainty to publish a receipt.
            val target = file(op.key, state)
            if (target.exists() || !temp.renameTo(target)) throw IOException("Cannot checkpoint submission")
        } finally { temp.delete() }
    }
    private fun load(key: String, names: List<String>? = markers()[key]): Entry {
        require(keyPattern.matches(key))
        if (names == null) throw IOException("Missing submission")
        val known = precedence.filter { file(key, it).name in names }
        if (known.size != names.size) return Entry(null, SubmissionState.UNCERTAIN)
        val state = known.first()
        // A damaged or newer checkpoint is not permission to replay the base file.
        return try { decode(key, state) }
        catch (_: IllegalArgumentException) { Entry(null, SubmissionState.UNCERTAIN) }
        catch (_: IOException) { Entry(null, SubmissionState.UNCERTAIN) }
    }
    private fun decode(key: String, state: SubmissionState): Entry {
        val path = file(key, state)
        require(path.length() in 1..2048L)
        val text = path.readText()
        val fields = text.split('\n')
        require(sha(text.substringBeforeLast('\n')) == fields.last())
        // Never reinterpret a retired or unknown database as the only remaining one.
        // Reject it before looking up a capture, decoding a TOC or issuing a receipt.
        require(fields.getOrNull(3) == VerificationDatabase.CTDB.name)
        if (fields.first() == "3") {
            val denied = state == SubmissionState.NOT_AUTHORIZED
            require(fields.size == (if (denied) 7 else 6) && fields[1] == state.name && fields[4] == key)
            val ref = Reference(fields[2], VerificationDatabase.CTDB, key)
            val receipt = if (denied) {
                require(keyPattern.matches(fields[5]))
                SubmissionReceipt(fields[5], state)
            } else null
            return Entry(ref, state, receipt)
        }
        // Legacy tombstones remain authoritative; never turn a legacy pending row into proof.
        val receipt = when (fields.first()) {
            "1" -> { require(fields.size == 8 && state != SubmissionState.PENDING); null } // No capture proof.
            "2" -> {
                require(fields.size == 9 && state == SubmissionState.NOT_AUTHORIZED && keyPattern.matches(fields[7]))
                SubmissionReceipt(fields[7], state)
            }
            else -> throw IOException("Unknown submission checkpoint")
        }
        require(fields[1] == state.name)
        val toc = fields[4].split(',').map(String::toInt)
        require(toc.size in 2..100)
        val tracks = List(toc.size-1) { VerificationTrack(it+1, toc[it], toc[it+1], true) }
        val disc = Lookup(fields[2], VerificationDatabase.CTDB, VerificationDiscLayout(tracks, toc.last()))
        val offset = fields[5].toInt()
        require(offset in -100000..100000 && keyPattern.matches(fields[6]))
        require(sha("${disc.body}:${fields[6]}:$offset") == key)
        return Entry(null, state, receipt)
    }

    /** Worker-only. Obtain a consent target without granting permission to queue or send. */
    fun prepare(jobId: String, database: VerificationDatabase,
                cancellation: VerificationCancellation = VerificationCancellation { false }): Submission? {
        cancellation.checkActive()
        return store.acquire(jobId, cancellation)?.use { Submission.derive(it, database, cancellation) }
    }

    fun enqueue(op: Submission, client: VerificationClient, consent: Consent?,
                cancellation: VerificationCancellation = VerificationCancellation { false }): SubmissionState {
        cancellation.checkActive()
        if (!client.permitsSubmission(op, consent)) return SubmissionState.NOT_AUTHORIZED
        val current = prepare(op.jobId, op.database, cancellation)
        if (current?.key != op.key) return SubmissionState.NOT_AUTHORIZED
        return synchronized(lock) {
            cancellation.checkActive()
            if (!client.permitsSubmission(current, consent)) return SubmissionState.NOT_AUTHORIZED
            val existing = markers()
            existing[op.key]?.let { return load(op.key, it).state }
            if (existing.size >= capacity) throw IOException("Submission queue full")
            save(Reference(op.jobId, op.database, op.key), SubmissionState.PENDING)
            SubmissionState.PENDING
        }
    }
    fun states(): Map<String, SubmissionState> = synchronized(lock) { markers().mapValues { (key, names) -> load(key, names).state } }
    fun receipt(key: String): SubmissionReceipt? = synchronized(lock) { load(key).receipt }
    fun pending(key: String, cancellation: VerificationCancellation = VerificationCancellation { false }): Submission? {
        val entry = synchronized(lock) { load(key) }
        val ref = entry.ref ?: return null
        if (entry.state != SubmissionState.PENDING) return null
        val op = prepare(ref.jobId, ref.database, cancellation) ?: return null
        return op.takeIf { it.key == key && synchronized(lock) { load(key) == entry } }
    }
    fun cancel(key: String): SubmissionState = synchronized(lock) {
        val (op, state) = load(key)
        if (state != SubmissionState.PENDING) return state
        checkNotNull(op)
        save(op, SubmissionState.CANCELLED)
        SubmissionState.CANCELLED
    }
    fun send(key: String, client: VerificationClient, consent: Consent?,
             cancellation: VerificationCancellation = VerificationCancellation { false }): SubmissionState {
        val entry = synchronized(lock) { load(key) }
        if (entry.state != SubmissionState.PENDING) return entry.state
        if (!client.offlineSubmissionFixture) return SubmissionState.NOT_AUTHORIZED
        val ref = checkNotNull(entry.ref)
        cancellation.checkActive()
        val lease = store.acquire(ref.jobId, cancellation) ?: return SubmissionState.NOT_AUTHORIZED
        return lease.use {
            val op = Submission.derive(lease, ref.database, cancellation)
            if (op?.key != key || !client.permitsSubmission(op, consent)) return SubmissionState.NOT_AUTHORIZED
            var attempted = false
            val receipt = try {
                client.submit(op, consent, cancellation) {
                    synchronized(lock) {
                        if (load(key) != entry || lease.expiresAtMillis <= System.currentTimeMillis()) return@synchronized false
                        save(ref, SubmissionState.UNCERTAIN)
                        attempted = true
                        true
                    }
                }
            } catch (failure: IOException) {
                if (!attempted) throw failure
                return SubmissionState.UNCERTAIN
            }
            synchronized(lock) {
                if (receipt == null) return load(key).state
                save(ref, receipt.status, receipt)
                receipt.status
            }
        }
    }
}

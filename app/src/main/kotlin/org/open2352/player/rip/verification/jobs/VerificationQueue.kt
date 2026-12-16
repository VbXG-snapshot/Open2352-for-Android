// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.jobs

import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.containsEntry
import org.open2352.player.rip.verification.entriesOrAbsent
import org.open2352.player.rip.verification.ctdb.CtdbDirectWorkflow
import org.open2352.player.rip.verification.publication.RepairPublicationJournal
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException

internal typealias Processor = (VerificationJobStore.Lease, VerificationCancellation) -> String

/** One serial writer, concurrent history readers. A published report marks completion
 * until it rolls out of history; its checkpoint remains independently available for repair.
 */
internal class VerificationQueue(private val root: File) {
    private val store = VerificationJobStore(root)
    private val jobs = File(root, "verification-jobs")
    private val reports = File(root, "verification-reports")

    fun pending(): List<String> {
        val done = published().map { it.nameWithoutExtension.substringAfter('_') }.toSet()
        return jobs.entriesOrAbsent().filter {
            validId(it.name) && it.name !in done && it.containsEntry("checkpoint") && !it.containsEntry(REPORTED)
        }.map { it.name }
    }

    private fun published() = reports.entriesOrAbsent().filter {
        it.extension == "txt" && it.name.substringBefore('_').toLongOrNull() != null
    }.sortedByDescending { it.name.substringBefore('_').toLong() }

    data class Entry(val id: String, val text: String)

    fun entries(): List<Entry> = try {
        published().take(HISTORY_LIMIT).mapNotNull {
            val id = it.nameWithoutExtension.substringAfter('_')
            if (!validId(id)) return@mapNotNull null
            try { Entry(id, it.readText()) } catch (_: IOException) { null }
        }
    } catch (_: IOException) { emptyList() }

    fun history(): List<String> = entries().map { it.text }

    /** Called on the same serial worker as drain; never derive identity from display text. */
    fun record(id: String, text: String, cancellation: VerificationCancellation) {
        require(validId(id))
        publish(id, text, cancellation)
        trim()
    }

    private fun trim() {
        val excess = published().drop(HISTORY_LIMIT)
        if (excess.isEmpty()) return
        val retained = jobs.entriesOrAbsent().associateBy { it.name }
        for (report in excess) {
            // Write the marker *before* removing the only other evidence of completion.
            val dir = retained[report.nameWithoutExtension.substringAfter('_')]
            if (dir != null) File(dir, REPORTED).createNewFile()
            if (!report.delete()) throw IOException("Cannot prune verification history")
        }
    }

    private fun publish(id: String, text: String, cancellation: VerificationCancellation) {
        if (!reports.isDirectory && !reports.mkdirs()) throw IOException("Cannot create report directory")
        val last = published().firstOrNull()?.name?.substringBefore('_')?.toLong() ?: 0L
        val target = File(reports, "${last + 1}_$id.txt")
        val part = File(reports, "$id.part")
        try {
            part.outputStream().use { out ->
                out.write(text.toByteArray())
                out.fd.sync()
            }
            cancellation.checkActive()
            if (!part.renameTo(target)) throw IOException("Cannot publish report")
        } finally {
            part.delete()
        }
    }

    /** Startup also sweeps interrupted captures when there is nothing to process. */
    fun nextDelay(): Long? {
        RepairPublicationJournal.sweep(root)
        val now = System.currentTimeMillis()
        var expiry = Long.MAX_VALUE
        val failures = store.sweep(now, false, { false }) { expiry = minOf(expiry, it) }
        trim()
        return when {
            false in failures.values || pending().isNotEmpty() -> 0L
            expiry == Long.MAX_VALUE -> null
            else -> (expiry - System.currentTimeMillis()).coerceAtLeast(0L)
        }
    }

    fun drainDirect(cancellation: VerificationCancellation,
                    direct: CtdbDirectWorkflow,
                    completed: (Entry) -> Unit = {}): Boolean =
        drainReports(cancellation, direct::report, completed)

    fun drain(cancellation: VerificationCancellation, process: Processor): Boolean =
        drainReports(cancellation, process) {}

    /** Return true for retryable failures only. Never delete an active capture or lease. */
    private fun drainReports(cancellation: VerificationCancellation, process: Processor,
                             completed: (Entry) -> Unit): Boolean = try {
        var retry = false in store.cleanup(verifyPcm = false, cancellation = cancellation).values
        for (id in pending()) {
            cancellation.checkActive()
            try {
                val lease = store.acquire(id, cancellation)
                if (lease == null) {
                    cancellation.checkActive()
                    if (!store.delete(id)) retry = true
                    continue
                }
                lease.use {
                    cancellation.checkActive()
                    val text = process(it, cancellation)
                    cancellation.checkActive()
                    // A job that expires during processing still deserves its completed report.
                    publish(id, text, cancellation)
                    completed(Entry(id, text))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                retry = true
            }
        }
        trim()
        retry
    } catch (_: IOException) { true }

    companion object {
        private const val HISTORY_LIMIT = 50
        private const val REPORTED = "reported"
        fun validId(id: String) = id.length == 36 && try {
            UUID.fromString(id).toString() == id
        } catch (_: IllegalArgumentException) { false }
    }
}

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
        val done = published().map { it.jobId }.toSet()
        return jobs.entriesOrAbsent().filter {
            validId(it.name) && it.name !in done && it.containsEntry("checkpoint") && !it.containsEntry(REPORTED)
        }.map { it.name }
    }

    private fun published() = reports.entriesOrAbsent().filter {
        it.extension == "txt" && it.name.substringBefore('_').toLongOrNull() != null
    }.sortedByDescending { it.name.substringBefore('_').toLong() }

    // The rename commits both TXT and its verdict identity. Legacy and offline reports
    // keep the original <sequence>_<job>.txt name and never inherit an online action.
    private val File.jobId get() = nameWithoutExtension.substringAfter('_').substringBefore('_')
    private val File.versionToken get() = nameWithoutExtension.substringAfter('_').substringAfter('_', "")
    data class Entry(val id: String, val text: String, val verdictVersion: String? = null)

    /** Inspect names, not readable bodies: even an unreadable newer TXT fences an old grant. */
    fun isCurrent(id: String, version: String): Boolean = try {
        val files = published().filter { it.jobId == id }
        // The first comparison saves evidence before publication so a stopped queue can resume.
        if (files.isEmpty()) !File(jobs, id).containsEntry(REPORTED)
        else files.firstOrNull { it.versionToken.isNotEmpty() }?.versionToken == version
    } catch (_: IOException) { false }

    fun entries(): List<Entry> = try {
        published().take(HISTORY_LIMIT).mapNotNull {
            val id = it.jobId
            if (!validId(id)) return@mapNotNull null
            try { Entry(id, it.readText(), it.versionToken.takeIf(::validId)) } catch (_: IOException) { null }
        }
    } catch (_: IOException) { emptyList() }

    fun history(): List<String> = entries().map { it.text }

    /** Called on the same serial worker as drain; never derive identity from display text. */
    fun record(id: String, text: String, cancellation: VerificationCancellation) =
        record(Entry(id, text), cancellation)

    fun record(entry: Entry, cancellation: VerificationCancellation) {
        publish(entry, cancellation)
        trim()
    }

    private fun trim() {
        val excess = published().drop(HISTORY_LIMIT)
        if (excess.isEmpty()) return
        val retained = jobs.entriesOrAbsent().associateBy { it.name }
        // Delete oldest first: an interrupted trim must never expose a superseded verdict.
        for (report in excess.asReversed()) {
            // Write the marker *before* removing the only other evidence of completion.
            val dir = retained[report.jobId]
            if (dir != null) File(dir, REPORTED).createNewFile()
            if (!report.delete()) throw IOException("Cannot prune verification history")
        }
    }

    private fun publish(entry: Entry, cancellation: VerificationCancellation) {
        val (id, text, version) = entry
        require(validId(id) && (version == null || validId(version)))
        if (!reports.isDirectory && !reports.mkdirs()) throw IOException("Cannot create report directory")
        val last = published().firstOrNull()?.name?.substringBefore('_')?.toLong() ?: 0L
        check(last in 0 until Long.MAX_VALUE)
        val suffix = if (version == null) "" else "_$version"
        val target = File(reports, "${last + 1}_$id$suffix.txt")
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
        drainReports(cancellation, direct::reportEntry, completed)

    fun drain(cancellation: VerificationCancellation, process: Processor): Boolean =
        drainReports(cancellation, { lease, stop -> Entry(lease.jobId, process(lease, stop)) }) {}

    /** Return true for retryable failures only. Never delete an active capture or lease. */
    private fun drainReports(cancellation: VerificationCancellation,
                             process: (VerificationJobStore.Lease, VerificationCancellation) -> Entry,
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
                    val entry = process(it, cancellation)
                    check(entry.id == id)
                    cancellation.checkActive()
                    // A job that expires during processing still deserves its completed report.
                    publish(entry, cancellation)
                    completed(entry)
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

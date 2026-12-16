// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.SessionInfo
import org.open2352.player.scsi.SessionProof
import org.open2352.player.rip.verification.DiscSnapshot
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.scsi.Toc

data class CtdbLocalChoices(val verification: Boolean, val accurateRip: Boolean, val ctdb: Boolean)

/** A confirmed draft has no authority until the user applies it and persistence succeeds. */
@ConsistentCopyVisibility
data class CtdbDirectChoice internal constructor(val previous: CtdbLocalChoices, val revision: Long) {
    internal companion object {
        fun confirmed(previous: CtdbLocalChoices) = CtdbDirectChoice(previous, 0L)
    }
}

/** Single application owner for UI subscriptions and recovered jobs. IO is serialized;
 * the transport predicate reads only volatile state, never waits for storage or a Drive. */
internal class CtdbDirectConsent(
    val root: () -> File, lookup: Boolean, download: Boolean,
    val repository: CtdbLookupRepository, val io: Executor,
    // Only for an independently established session (e.g. the offline test transport).
    val trustedSession: (DiscSnapshot) -> Boolean = { false },
    // The application explicitly supplies a worker independent of prefetch and queued enables.
    private val revokeIo: Executor = Executor { it.run() }
) {
    companion object {
        const val available = CtdbDirectPolicy.directLookupAllowed && CtdbDirectPolicy.directRecoveryDownloadAllowed
        private var instance: CtdbDirectConsent? = null
        @Synchronized fun shared(context: Context): CtdbDirectConsent {
            val app = context.applicationContext
            return instance ?: CtdbDirectConsent({ app.noBackupFilesDir }, CtdbDirectPolicy.directLookupAllowed,
                CtdbDirectPolicy.directRecoveryDownloadAllowed, CtdbLookupRepository(),
                Executors.newSingleThreadExecutor(), revokeIo = Executors.newSingleThreadExecutor()).also { instance = it }
        }
    }

    val enabled = lookup && download
    private val file get() = File(root(), "ctdb-direct-consent")
    private val activation get() = File(root(), "ctdb-direct-active")
    private val blocked get() = File(root(), "ctdb-direct-blocked")
    // Only workers acquire this lock. Settings must be able to revoke a live token
    // even while a superseded enable is blocked in fsync.
    private val storage = Any()
    @Volatile private var change = 0L
    private var persistedOff = false
    @Volatile private var loaded = false
    @Volatile var choice: CtdbDirectChoice? = null
        private set
    @Volatile private var token: CtdbDirectAccess? = null

    // Neither a legacy grant, a half-written enable nor one surviving record after a
    // failed revoke is authority. Both independently synced records must agree.
    private fun readChoice(): CtdbDirectChoice? {
        val fields = file.readDirectRecord() ?: return null
        if (root().list()?.contains(blocked.name) != false) return null
        if (fields.size != 5 || fields[0] != "1" ||
            activation.readDirectRecord() != listOf("1", fields[1])) return null
        val revision = fields[1].toLongOrNull()?.takeIf { it > 0 && it.toString() == fields[1] } ?: return null
        val previous = CtdbLocalChoices(fields[2].toBooleanStrictOrNull() ?: return null,
            fields[3].toBooleanStrictOrNull() ?: return null, fields[4].toBooleanStrictOrNull() ?: return null)
        return CtdbDirectChoice(previous, revision)
    }

    private fun grant(value: CtdbDirectChoice) = CtdbDirectAccess(value.revision) {
        enabled && choice == value && token?.revision == value.revision
    }

    /** Worker-only. A racing settings commit always wins over startup restoration. */
    fun restore(): CtdbDirectChoice? {
        if (!enabled || loaded) return choice?.takeIf { it.revision == token?.revision }
        val saved = try { readChoice() } catch (_: Exception) { null }
        synchronized(this) {
            if (!loaded) {
                choice = saved
                token = saved?.let(::grant)
                loaded = true
            }
            return choice?.takeIf { it.revision == token?.revision }
        }
    }

    /** Truncation + fsync invalidates an existing inode even if unlink is denied. Never
     * infer absence from exists() on an unreadable directory. Try BOTH records on error. */
    private fun File.invalidate() {
        try {
            outputStream().use { it.fd.sync() }
        } catch (e: Exception) {
            if (!delete()) throw e
        }
    }

    private fun invalidateRecords() {
        // Presence alone vetoes restore, including a torn marker or two inaccessible
        // grant files. Only a new explicit grant may remove this veto.
        val marker = runCatching { blocked.outputStream().use { it.fd.sync() } }
        val first = runCatching { activation.invalidate() }
        file.invalidate()
        first.getOrThrow()
        marker.getOrThrow()
    }

    private fun persist(next: CtdbDirectChoice?, serial: Long) = synchronized(storage) {
        check(serial == change) { "Superseded consent" }
        invalidateRecords()
        if (next != null) {
            val local = next.previous
            // Windows cannot rename onto an existing file. Both are already inert.
            file.delete()
            activation.delete()
            file.writeDirectRecord("1;${next.revision};${local.verification};${local.accurateRip};${local.ctdb}")
            check(serial == change) { "Superseded consent" }
            activation.writeDirectRecord("1;${next.revision}")
            check(serial == change && blocked.delete()) { "Could not activate consent" }
        }
        val current = synchronized(this) {
            if (serial != change) false else {
                token = next?.let(::grant)
                persistedOff = next == null
                true
            }
        }
        if (!current && next != null) invalidateRecords()
        check(current) { "Superseded consent" }
    }

    /** Compatibility for non-UI callers. A returned draft identifies a request, not a
     * persistence receipt. Settings must use commitAsync before acknowledging Apply. */
    fun commit(draft: CtdbDirectChoice?): CtdbDirectChoice? {
        val outcome = AtomicReference<Result<CtdbDirectChoice?>?>()
        val pending = request(draft, outcome::set)
        val completed = outcome.get() ?: return pending
        return completed.getOrElse { if (it is IOException) throw it else null }
    }

    /** Completion may run inline or on a worker. A positive revision can retain an
     * existing applied grant but must never resurrect a stale or pending one. */
    fun commitAsync(draft: CtdbDirectChoice?, complete: (Result<CtdbDirectChoice?>) -> Unit) {
        request(draft, complete)
    }

    private fun request(draft: CtdbDirectChoice?, complete: (Result<CtdbDirectChoice?>) -> Unit): CtdbDirectChoice? {
        val serial: Long
        val old: CtdbDirectAccess?
        val next: CtdbDirectChoice?
        synchronized(this) {
            if (!enabled || (draft == null && persistedOff) || (draft != null && draft.revision != 0L)) {
                val retained = draft != null && draft == choice && token != null
                if (draft == null || retained) complete(Result.success(draft))
                else complete(Result.failure(IllegalStateException("No active consent")))
                return draft?.takeIf { retained }
            }
            serial = ++change
            next = draft?.copy(revision = UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE)
            old = token
            token = null // Stops every transport predicate immediately, even before disconnect.
            choice = next
            persistedOff = false
            loaded = true
        }
        fun failure(e: Exception): Result<CtdbDirectChoice?> {
            synchronized(this) { if (serial == change) choice = null }
            return Result.failure(IOException("CTDB consent not saved", e))
        }
        val worker = if (next == null) revokeIo else io
        try {
            worker.execute {
                old?.revoke()
                val result = try {
                    persist(next, serial)
                    Result.success(next)
                } catch (e: Exception) { failure(e) }
                complete(result)
            }
        } catch (e: RejectedExecutionException) {
            complete(failure(e))
        }
        return next
    }

    fun access(): CtdbDirectAccess? = token?.takeIf { it.revision == choice?.revision }

    /** Worker-only, with a live, freshly verified lease. Never use current media for a job. */
    fun accessFor(lease: VerificationJobStore.Lease): CtdbDirectAccess? {
        val current = restore() ?: return null
        val state = CtdbDirectStateV1.read(root(), lease) ?: return null
        if (state.consentRevision != current.revision || readChoice() != current) return null
        return access()?.takeIf { it.revision == state.consentRevision }
    }
}

/** One main-thread subscription per media generation. It never owns the job's subscription. */
internal class CtdbPrefetch(private val consent: CtdbDirectConsent,
                           private val delivery: Executor = Executor { it.run() },
                           private val result: (CtdbQueryStatus) -> Unit) {
    private class Media(val toc: Toc, val generation: Long?, val choice: CtdbDirectChoice, trusted: Boolean) {
        val proven = AtomicBoolean(trusted || toc.hasSingleSessionProof(generation, choice.revision))
        val proofAtInsertion = proven.get()
        val status = AtomicReference(CtdbQueryStatus.PENDING)
        val slot = CtdbPrefetchSlot(generation)
        var subscription: Closeable? = null // consent IO worker only
    }
    @Volatile private var current: Media? = null

    fun media(toc: Toc?, generation: Long?) {
        val previous = current
        val choice = consent.choice
        val next = if (toc != null && choice != null && SessionInfo.candidate(toc.discSnapshot))
            Media(toc, generation, choice, consent.trustedSession(toc.discSnapshot)) else null
        if (previous != null && next != null && previous.generation == generation && previous.choice == choice) {
            // Only an independently proven reparse can share a flight. Pending USB proof
            // belongs to its exact TOC, and a missing generation cannot identify a reinsert.
            if (previous.toc === toc && previous.proofAtInsertion == next.proofAtInsertion) return
            if (generation != null && generation > 0 && previous.proven.get() && next.proofAtInsertion &&
                previous.toc.discSnapshot.descriptors == next.toc.discSnapshot.descriptors) return
        }
        current = next
        if (previous == null && next == null) return
        consent.io.execute {
            previous?.subscription?.close()
            if (next != null) subscribe(next)
        }
    }

    private fun subscribe(next: Media) {
        if (current !== next || !next.proven.get() || next.subscription != null) return
        val access = consent.access()?.takeIf { it.revision == next.choice.revision } ?: return
        val layout = next.toc.discSnapshot.layout ?: return
        next.subscription = consent.repository.prefetch(layout, access,
            eligible = { current === next && next.proven.get() }, slot = next.slot) { response ->
            if (current !== next || consent.access() !== access) return@prefetch
            val status = response.fold({ if (it.entries.isEmpty()) CtdbQueryStatus.NOT_LISTED else CtdbQueryStatus.FOUND },
                { CtdbQueryStatus.FAILED })
            next.status.set(status)
            delivery.execute { if (current === next && consent.access() === access) result(status) }
        }
    }

    private fun handoff(active: Media): CtdbCaptureHandoff {
        val raw = active.toc.discSnapshot.descriptors.joinToString("|") { "${it.number}:${it.adrControl}:${it.startLba}" }
        return CtdbCaptureHandoff(consent, active.choice.revision, raw, active.status::get, active.proven::get, active.slot)
    }

    fun capture(choice: CtdbDirectChoice?): CtdbCaptureHandoff? {
        val active = current ?: return null
        return if (active.proven.get() && active.choice == choice && consent.choice == choice) handoff(active) else null
    }

    class Preflight(val handoff: CtdbCaptureHandoff, val run: (Drive, () -> Boolean) -> SessionProof)

    /** Preparation performs no I/O. Only RipEngine's existing exclusive preflight may
     * run this operation. A queued consent write is not a grant and is never awaited. */
    fun preparePreflight(choice: CtdbDirectChoice?, toc: Toc, generation: Long): Preflight? {
        val active = current ?: return null
        if (generation <= 0 || active.generation != generation || active.toc !== toc || active.proven.get() ||
            choice == null || choice != active.choice || choice != consent.choice) return null
        return Preflight(handoff(active)) { drive, sameMedia ->
            fun allowed() = current === active && !active.proven.get() && consent.access()?.revision == choice.revision
            val proof = drive.probeSingleSession(toc.discSnapshot, sameMedia, ::allowed)
            when {
                proof != SessionProof.SINGLE -> proof
                !sameMedia() -> SessionProof.STALE
                !allowed() -> SessionProof.SKIPPED
                else -> {
                    active.proven.set(true)
                    consent.io.execute { subscribe(active) }
                    SessionProof.SINGLE
                }
            }
        }
    }
}

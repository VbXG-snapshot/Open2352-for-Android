// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.Closeable
import java.util.concurrent.CancellationException

/** No production service configured. XML interoperability is not authority to access a host. */
internal object CtdbDirectPolicy {
    // A reviewed origin and a separate release decision are both required. Neither
    // can be supplied by preferences, a response, an Intent or a pending capture.
    val mirror: CtdbMirror? = null
    const val directLookupAllowed = false
    const val directRecoveryDownloadAllowed = false
}

/** One instance per applied consent generation, shared by jobs and prefetch. The
 * predicate must include the current revision. Revocation is permanent and synchronous. */
internal class CtdbDirectAccess private constructor(val revision: Long, val service: CtdbService,
                                                     val recoveryAllowed: Boolean, private val current: (Long?) -> Boolean) {
    constructor(revision: Long, service: CtdbService, recoveryAllowed: Boolean = false, current: () -> Boolean) :
        this(revision, service, recoveryAllowed, { _ -> current() })

    constructor(revision: Long, service: java.net.URI, recoveryAllowed: Boolean = false, current: () -> Boolean) :
        this(revision, CtdbService.injected(service), recoveryAllowed, current)

    /** Check the parent first, then the flight's live subscribers against the transport's
     * exact clock sample. A lookup flight never inherits the recovery capability. */
    internal fun lookupFlight(wanted: (Long?) -> Boolean) = CtdbDirectAccess(revision, service, false) { sampledAt ->
        checkActive()
        wanted(sampledAt)
    }

    internal fun recoveryTransfer(wanted: () -> Boolean) = CtdbDirectAccess(revision, service, recoveryAllowed) { _ ->
        checkActive()
        wanted()
    }

    // A lookup flight or a repair transfer checks its parent through current().
    // A parent may already be revoked while its child listener is still queued.
    // Serialize only state transitions, never predicates, clocks or socket calls.
    private companion object {
        val dispatchLock = Any()
        var revocationEpoch = 0L
    }

    @Volatile private var revoked = false
    private class Listener(val cancel: () -> Unit)
    private val listeners = mutableSetOf<Listener>()

    /** The final authorization callback checks this token and any parent grants.
     * A stable epoch proves none was revoked between that check and the claim.
     * An unrelated revocation just revalidates; it does not cancel this job. */
    internal fun claimDispatch(validate: () -> Unit) {
        while (true) {
            val before = synchronized(dispatchLock) { revocationEpoch }
            validate()
            synchronized(dispatchLock) {
                if (revoked) throw CtdbDirectException(CtdbDirectException.Kind.NOT_AUTHORIZED)
                if (before == revocationEpoch) return // Dispatch linearizes here, before any blocking I/O.
            }
        }
    }

    internal fun checkActive() = checkActive(null)

    internal fun checkActive(sampledAt: Long?) {
        // Revision zero is an uncommitted settings draft. A revoke can race current().
        if (revoked || revision <= 0 || !current(sampledAt) || revoked) {
            throw CtdbDirectException(CtdbDirectException.Kind.NOT_AUTHORIZED)
        }
        if (Thread.currentThread().isInterrupted) throw CancellationException()
    }

    internal fun onRevoke(cancel: () -> Unit): Closeable {
        checkActive()
        val listener = Listener(cancel)
        synchronized(dispatchLock) {
            if (revoked) throw CtdbDirectException(CtdbDirectException.Kind.NOT_AUTHORIZED)
            listeners.add(listener)
        }
        return Closeable { synchronized(dispatchLock) { listeners.remove(listener) } }
    }

    fun revoke() {
        val callbacks = synchronized(dispatchLock) {
            if (revoked) return
            revoked = true
            revocationEpoch++
            listeners.toList().also { listeners.clear() }
        }
        callbacks.forEach { runCatching(it.cancel) }
    }
}

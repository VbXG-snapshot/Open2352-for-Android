// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.Closeable
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

/** Share a repository and an access instance across insertion, settings and rip jobs.
 * Drop the UI subscription on media change, not the job's independent subscription. */
internal class CtdbLookupRepository(
    private val client: CtdbDirectClient = CtdbDirectClient(),
    private val executor: Executor = workers,
    // Distinct service permission for one capture to finish processing its own lookup.
    // No production permission yet. This is never a fallback cache lifetime.
    private val handoffMillis: Long = client.transport.mirror?.handoffMillis ?: 0
) {
    val service get() = client.transport.service?.takeIf { client.transport.lookupAllowed }
    val readOnly get() = client.transport.mirror != null

    private companion object {
        val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8)).apply {
            allowCoreThreadTimeOut(true)
        }
    }
    private inner class Subscriber(private val eligible: () -> Boolean, val slot: CtdbPrefetchSlot?, val jobId: String?,
                                   private val expires: Long?, val receive: (Result<CtdbDirectLookup>) -> Unit) {
        @Volatile var closed = false
        // Expiry and cancellation are terminal for this subscription, even if a later
        // callback resets its flag or the clock rolls back. Still wake a waiting job.
        @Volatile private var invalid = false
        fun observe(time: Long) {
            if (expires != null && time >= expires) invalid = true
        }
        fun active(sampledAt: Long? = null): Boolean {
            if (closed || invalid) return false
            try {
                if (expires != null) observe(sampledAt ?: client.transport.now())
                if (!invalid && !eligible()) invalid = true
                if (expires != null) observe(System.currentTimeMillis())
            } catch (_: Exception) { invalid = true }
            return !invalid && !closed
        }
    }
    private data class Key(val endpoint: URI, val access: CtdbDirectAccess)
    private class Flight(access: CtdbDirectAccess) {
        // The transport evaluates this predicate at every dispatch, redirect and retry.
        // Iterate a snapshot so no subscriber or parent predicate runs under a repository lock.
        val listeners = CopyOnWriteArraySet<Subscriber>()
        val token = access.lookupFlight { sampledAt ->
            // Even a subscriber after the first live one must not regain eligibility
            // if the clock moves backwards before response delivery.
            if (sampledAt != null) for (listener in listeners) listener.observe(sampledAt)
            listeners.any { it.active(sampledAt) }
        }
    }
    private class Cached(val records: CtdbDirectLookup, val expires: Long)
    private val flights = mutableMapOf<Key, Flight>()
    private val cache = linkedMapOf<Key, Cached>()

    // Not indexed by layout: only the exact slot's first bound job can remove its receipt.
    // Keep this bounded even for abandoned captures. Receipt creation and disposal register
    // with the parent token outside the flights lock; revoke can race either operation.
    private val handoffs = linkedSetOf<Handoff>()
    private class Fetched(val records: CtdbDirectLookup, val handoff: Handoff? = null)
    private inner class Handoff(val key: Key, val slot: CtdbPrefetchSlot, val records: CtdbDirectLookup) {
        private val received = client.transport.now()
        private val started = System.nanoTime()
        fun fresh(): Boolean {
            val limit = handoffMillis.coerceAtMost(86_400_000L)
            return client.transport.now() - received in 0 until limit &&
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < limit
        }
        var revoked = false // guarded by flights
        val registration = key.access.onRevoke {
            synchronized(flights) {
                revoked = true
                handoffs.remove(this)
            }
        }
    }

    /** For background workers only. Interrupting a waiter detaches it without
     * cancelling another listener's job. */
    fun lookup(layout: VerificationDiscLayout, access: CtdbDirectAccess): CtdbDirectLookup {
        val ready = CountDownLatch(1)
        var answer: Result<CtdbDirectLookup>? = null
        prefetch(layout, access) { answer = it; ready.countDown() }.use {
            try {
                ready.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException()
            }
            access.checkActive()
            return checkNotNull(answer).getOrThrow()
        }
    }

    /** Callback runs on a worker, or inline for validation errors. Marshal UI work
     * to main and recheck the media generation there. Never wait on the UI thread. */
    fun prefetch(layout: VerificationDiscLayout, access: CtdbDirectAccess,
                 eligible: () -> Boolean = { true }, slot: CtdbPrefetchSlot? = null,
                 lease: VerificationJobStore.Lease? = null, callback: (Result<CtdbDirectLookup>) -> Unit): Closeable {
        // Keep the deadline, never a lease or its PCM, in the shared flight. The transport
        // clock can advance while queued; the capture's wall-clock expiry is also binding.
        val subscriber = Subscriber(eligible, slot, lease?.jobId, lease?.expiresAtMillis, callback)
        val key = try {
            client.transport.authorize(access)
            if (!subscriber.active()) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
            Key(client.endpoint(layout), access)
        } catch (e: CtdbDirectException) {
            callback(Result.failure(e))
            return Closeable {}
        }
        val (flight, start) = joinOrDeliver(key, subscriber, lease) ?: return Closeable {}
        if (start) {
            try {
                executor.execute {
                    val result = try {
                        Result.success(fetch(key, flight, layout))
                    } catch (e: Exception) { Result.failure(e) }
                    finish(key, flight, result)
                }
            } catch (_: RejectedExecutionException) {
                finish(key, flight, Result.failure(CtdbDirectException(Kind.BUSY)))
            }
        }
        return Closeable {
            subscriber.closed = true
            val cancel = synchronized(flights) {
                flight.listeners.remove(subscriber)
                if (flight.listeners.isEmpty() && flights[key] === flight) {
                    flights.remove(key)
                    true
                } else false
            }
            if (cancel) flight.token.revoke()
        }
    }

    /** Take a receipt or join the flight in one transition, so a concurrent completion
     * cannot force a second send. Dispose and check the clock outside this lock. */
    private fun joinOrDeliver(key: Key, subscriber: Subscriber,
                              lease: VerificationJobStore.Lease?): Pair<Flight, Boolean>? {
        val manifest = if (lease != null && handoffMillis > 0) CaptureManifest.parse(lease) else null
        while (true) {
            val receipt = synchronized(flights) {
                val match = if (manifest == null || subscriber.jobId == null) null else handoffs.firstOrNull {
                    it.key == key && it.slot.belongsTo(subscriber.jobId) && it.slot.matches(manifest)
                }
                if (match == null) {
                    val start = key !in flights
                    val flight = flights.getOrPut(key) { Flight(key.access) }
                    flight.listeners.add(subscriber)
                    return flight to start
                }
                handoffs.remove(match)
                match
            }
            receipt.registration.close()
            if (!receipt.fresh()) continue
            deliver(key, subscriber, Result.success(receipt.records))
            return null
        }
    }

    private fun fetch(key: Key, flight: Flight, layout: VerificationDiscLayout): Fetched {
        key.access.onRevoke(flight.token::revoke).use {
            client.transport.authorize(flight.token)
            val now = client.transport.now()
            synchronized(cache) {
                cache[key]?.takeIf { it.expires > now }?.let { return Fetched(it.records) }
                cache.remove(key)
            }
            val response = client.query(layout, flight.token)
            if (response.cacheMillis > 0) {
                val expires = client.transport.now() + response.cacheMillis
                flight.token.checkActive()
                synchronized(cache) {
                    if (cache.size >= 4) cache.remove(cache.keys.first())
                    cache[key] = Cached(response.records, expires)
                }
            }
            // Never extend cache freshness or turn a cache hit into a new receipt.
            if (handoffMillis > 0 && client.transport.cacheMillis == 0L) {
                val source = flight.listeners.firstOrNull { it.slot != null && it.active() }?.slot
                if (source?.generation != null && source.generation > 0) {
                    return Fetched(response.records, Handoff(key, source, response.records))
                }
            }
            return Fetched(response.records)
        }
    }

    private fun finish(key: Key, flight: Flight, result: Result<Fetched>) {
        val receipt = result.getOrNull()?.handoff
        var dispose = receipt
        val targets = synchronized(flights) {
            if (flights[key] !== flight) emptyList() else {
                flights.remove(key)
                val listeners = flight.listeners.toList()
                if (receipt != null && !receipt.revoked && listeners.any { it.slot === receipt.slot && !it.closed } &&
                    listeners.none { it.jobId != null && receipt.slot.belongsTo(it.jobId) }) {
                    dispose = if (handoffs.size >= 4) handoffs.first().also { handoffs.remove(it) } else null
                    handoffs.add(receipt)
                }
                listeners
            }
        }
        dispose?.registration?.close()
        val records = result.map { it.records }
        for (sub in targets) deliver(key, sub, records)
    }

    private fun deliver(key: Key, sub: Subscriber, result: Result<CtdbDirectLookup>) {
        if (sub.closed) return
        val checked = if (!sub.active()) Result.failure(CtdbDirectException(Kind.NOT_AUTHORIZED))
            else result.mapCatching { key.access.checkActive(); it }
        // A detached or failed view must not starve a job waiting for the same result.
        try { sub.receive(checked) } catch (_: RuntimeException) { return }
    }
}

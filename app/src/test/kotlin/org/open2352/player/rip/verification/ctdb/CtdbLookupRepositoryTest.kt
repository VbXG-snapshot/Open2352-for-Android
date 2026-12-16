// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

class CtdbLookupRepositoryTest {
    @Test fun coalescesInFlightIncludingJobHandoffButNotOtherLayoutsOrNewConsent() {
        val pending = mutableListOf<Runnable>()
        val sent = mutableListOf<String>()
        val repo = CtdbLookupRepository(offlineClient { sent.add(it.toString()); OfflineHttps(it) }, Executor { pending.add(it) })
        val access = consent()
        val otherDisc = VerificationDiscLayout(listOf(VerificationTrack(1, 0, 601, true)), 601)
        val callbacks = mutableListOf<String>()
        val old = repo.prefetch(directDisc, access) { callbacks.add("old") }
        repo.prefetch(directDisc, access) { it.getOrThrow(); callbacks.add("job") }
        old.close()
        repo.prefetch(otherDisc, access) { it.getOrThrow(); callbacks.add("new") }
        repo.prefetch(directDisc, consent()) { it.getOrThrow(); callbacks.add("revision") }
        assertTrue(sent.isEmpty())
        assertEquals(3, pending.size)
        pending.forEach { it.run() }
        assertEquals(listOf("job", "new", "revision"), callbacks)
        assertEquals(listOf(lookupUrl, lookupUrl.replace("300:", ""), lookupUrl), sent)
    }

    @Test fun revokedOrAbandonedQueuedWorkDoesNotOpenAConnection() {
        val pending = mutableListOf<Runnable>()
        val repo = CtdbLookupRepository(offlineClient { error("revoked") }, Executor { pending.add(it) })
        val access = consent()
        repo.prefetch(directDisc, consent()) { fail("abandoned callback") }.close()
        var failure: Throwable? = null
        repo.prefetch(directDisc, access) { failure = it.exceptionOrNull() }
        access.revoke()
        pending.forEach { it.run() }
        assertEquals(Kind.NOT_AUTHORIZED, (failure as CtdbDirectException).kind)
    }

    @Test fun cacheRequiresBothPermissionsAndHonorsShorterLifetime() {
        for ((cap, directive, hit) in listOf(Triple(0L, "max-age=10", false), Triple(5000L, "no-store", false),
            Triple(5000L, "max-age=1", true), Triple(1000L, "max-age=60", true))) {
            var now = 2000L
            var sent = 0
            val client = offlineClient(cacheMillis = cap, now = { now }) { url ->
                sent++; OfflineHttps(url, headers = mapOf("Cache-Control" to directive))
            }
            val repo = CtdbLookupRepository(client, Executor { it.run() })
            val access = consent()
            repo.lookup(directDisc, access)
            now += 999
            repo.lookup(directDisc, access)
            assertEquals(if (hit) 1 else 2, sent)
            now++
            repo.lookup(directDisc, access)
            assertEquals(if (hit) 2 else 3, sent)
            access.revoke()
            failure(Kind.NOT_AUTHORIZED) { repo.lookup(directDisc, access) }
            repo.lookup(directDisc, consent())
            assertEquals(if (hit) 3 else 4, sent)
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.function.LongSupplier

// Only a constructor-injected local fixture can supply records. No URL or transport fallback.
internal class LookupProxy(private val fixture: Server.Lookup?, private val clock: LongSupplier) {
    private class Answer(val json: String, val ttlMillis: Long)
    private class Cached(val answer: Answer, val expires: Long)

    private class Channel {
        var busy = false
        var draining: Thread? = null
        var retryAt = 0L
        var delay = 1000L
    }

    private val cache = LinkedHashMap<Server.Disc, Cached>(CAPACITY, 0.75f, true)
    private val channel = Channel()
    private val snapshotChannel = Channel()

    fun capabilities(): String {
        val mode = if (fixture == null) "NOT_AUTHORIZED" else "LOCAL_MOCK"
        return """{"CTDB":"$mode"}"""
    }

    fun lookup(disc: Server.Disc): String {
        Request.require(disc.database == "CTDB")
        if (fixture == null) return json(disc, "NOT_AUTHORIZED", "[]")
        return run(channel, cached = {
            val hit = cache[disc]
            if (hit != null && clock.asLong < hit.expires) hit.answer
            else {
                cache.remove(disc)
                null
            }
        }, save = { answer ->
            cache[disc] = Cached(answer, clock.asLong + answer.ttlMillis)
            if (cache.size > CAPACITY) cache.pollFirstEntry()
        }) { validate(disc, fixture.find(disc)) }.json
    }

    @JvmRecord
    data class SnapshotReply(val version: String, val complete: Boolean, val xml: String)

    fun snapshot(source: CtdbSnapshot.Source, toc: String): SnapshotReply {
        val id = Request.snapshotId(toc)
        // No v1 cache or TTL: a publication can replace counts or coverage on every call.
        return run(snapshotChannel) {
            val snapshot = source.find(id) ?: throw Server.Problem(503, "UPSTREAM_UNAVAILABLE")
            SnapshotReply(snapshot.version, snapshot.complete, snapshot.xml(id, toc))
        }
    }

    private fun <T : Any> run(
        channel: Channel,
        cached: () -> T? = { null },
        save: (T) -> Unit = {},
        query: Callable<T>
    ): T {
        val task = FutureTask(query)
        val worker = synchronized(channel) {
            cached()?.let { return it }
            if (clock.asLong < channel.retryAt) throw Server.Problem(503, "UPSTREAM_BACKOFF")
            // Interrupt is cooperative: retain the slot until a timed-out worker really exits.
            if (channel.busy || channel.draining?.isAlive == true) throw Server.Problem(503, "UPSTREAM_BUSY")
            Thread.startVirtualThread(task).also { channel.busy = true }
        }
        var answer: T? = null
        var rejectedSnapshot = false
        try {
            if (!worker.join(TIMEOUT)) {
                worker.interrupt()
                throw Server.Problem(504, "UPSTREAM_TIMEOUT")
            }
            answer = task.get()
            return answer
        } catch (_: InterruptedException) {
            worker.interrupt()
            Thread.currentThread().interrupt()
            throw Server.Problem(503, "UPSTREAM_UNAVAILABLE")
        } catch (e: ExecutionException) {
            // A v2 rejection (413/502) concerns one TOC, not the whole source (503/504).
            val code = (e.cause as? Server.Problem)?.code
            rejectedSnapshot = channel === snapshotChannel && (code == 413 || code == 502)
            if (code == 502) badReference()
            if (rejectedSnapshot) throw Server.Problem(413, "TOO_LARGE")
            throw Server.Problem(503, "UPSTREAM_UNAVAILABLE")
        } finally {
            synchronized(channel) {
                channel.busy = false
                channel.draining = worker.takeIf { it.isAlive }
                if (answer != null) {
                    save(answer)
                    channel.retryAt = 0
                    channel.delay = 1000
                } else if (!rejectedSnapshot) {
                    channel.retryAt = clock.asLong + channel.delay
                    channel.delay = minOf(channel.delay * 2, 60_000)
                }
            }
        }
    }

    private fun validate(disc: Server.Disc, reply: Server.Reply?): Answer {
        if (reply == null || disc != reply.disc) badReference()
        val records = reply.records ?: badReference()
        if (records.size > 1024) badReference()
        val body = records.joinToString(separator = ",", prefix = "[", postfix = "]") { ref ->
            if (ref?.checksum == null) badReference()
            ref.json()
        }
        val empty = records.isEmpty()
        val status = if (empty) "NO_REFERENCE" else "OK"
        return Answer(json(disc, status, body), if (empty) 60_000 else 300_000)
    }

    private fun badReference(): Nothing = throw Server.Problem(502, "BAD_REFERENCE")

    private fun json(disc: Server.Disc, status: String, records: String): String =
        """{"version":${disc.version},"database":"${disc.database}","status":"$status","records":$records}"""

    private companion object {
        private const val CAPACITY = 32
        val TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}

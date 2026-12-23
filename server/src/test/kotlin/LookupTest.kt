// SPDX-License-Identifier: Apache-2.0
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object LookupTest {
    private const val CT = ServerTest.CT
    private const val EMPTY = """{"version":1,"database":"CTDB","status":"NO_REFERENCE","records":[]}"""
    private const val V2 = "/v2/ctdb?toc=0:300:601"
    private const val OTHER_V2 = "/v2/ctdb?toc=0:300:602"
    private const val TOC = "0:300:601"
    private const val TOCID = "j6moIJ7BQ.UbkFim8VxSJQR3110-"
    private const val XML = """<ctdb xmlns="http://db.cuetools.net/ns/mmd-1.0#">"""

    // CTDB IDs are relative to the first track. All shifts have the same ID.
    private fun shifted(n: Int): String = CT.replace("0,300,601", "$n,${300 + n},${601 + n}")

    private fun check(ok: Boolean, message: String) {
        if (!ok) throw AssertionError(message)
    }

    private fun lookup(body: String, code: Int, expected: String): String = ServerTest.post("lookup", body, code, expected)

    private fun otherDisc(id: String): CtdbSnapshot = CtdbSnapshot(
        "other", true, id, listOf(CtdbSnapshot.Entry(42, "0:300:602", 0, 1, null, null, null, null))
    )

    private fun unconfiguredV2(root: Path) {
        val calls = AtomicInteger()
        val state = root.resolve("disabled-v2")
        val legacy = Server.Lookup { disc ->
            calls.incrementAndGet()
            Server.Reply(disc, listOf(Server.Reference(0, "e4271471", 1, 68, 0)))
        }
        for (v1 in listOf(false, true)) {
            ServerTest.start(state, if (v1) legacy else null, 20).use {
                ServerTest.call("GET", V2, null, "", 401, "UNAUTHORIZED")
                ServerTest.call("GET", V2, ServerTest.A, "", 403, "\"version\":2,\"status\":\"NOT_AUTHORIZED\"")
                ServerTest.call("POST", V2, ServerTest.A, CT, 405, "METHOD")
                ServerTest.call("GET", "/v2/recovery", ServerTest.A, "", 404, "NOT_FOUND")
                ServerTest.post("/v2/uploads", CT, 404, "NOT_FOUND")
                ServerTest.post("/v2/submissions", CT, 404, "NOT_FOUND")
                check(calls.get() == 0, "v2 reached a v1 fixture")
            }
        }
        try {
            Server(state, 0, setOf(ServerTest.A), ServerTest.now::get, null, 10, emptyMap()) { id ->
                CtdbSnapshot("demo", true, id, emptyList())
            }.use { throw AssertionError("read-only v2 enabled alongside writable experiment") }
        } catch (_: IllegalArgumentException) {
            check(Files.notExists(state), "disabled v2 created state")
        }
    }

    private fun xml(route: String, snapshot: String, complete: Boolean): String {
        val response = ServerTest.send("GET", route, ServerTest.A, "")
        check(response.statusCode() == 200, "expected XML, got ${response.statusCode()} ${response.body()}")
        val headers = response.headers()
        check(
            headers.allValues("Content-Type") == listOf("application/xml; charset=utf-8") &&
                headers.allValues("Cache-Control") == listOf("no-store") &&
                headers.allValues("X-Open2352-Protocol") == listOf("2") &&
                headers.allValues("X-Open2352-Snapshot") == listOf(snapshot) &&
                headers.allValues("X-Open2352-Complete") == listOf(complete.toString()) &&
                headers.allValues("Content-Length") == listOf(response.body().length.toString()) &&
                headers.allValues("Location").isEmpty() && headers.allValues("Content-Encoding").isEmpty(),
            "bad headers: $headers"
        )
        ServerTest.checks++
        return response.body()
    }

    private fun requestsV2(root: Path) {
        val calls = AtomicInteger()
        val source = CtdbSnapshot.Source { id ->
            calls.incrementAndGet()
            CtdbSnapshot("a", true, id, emptyList())
        }
        ServerTest.start(root, null, 40, source).use {
            rejectedCredentials("GET", V2, "")
            for (method in listOf("POST", "PUT", "DELETE", "PATCH")) {
                ServerTest.call(method, V2, ServerTest.A, CT, 405, "METHOD")
            }
            ServerTest.call("GET", V2, ServerTest.A, CT, 413, "TOO_LARGE")
            val invalid = listOf(
                "", "?", "?toc=", "?toc=0", "?toc=0:0", "?toc=0:1:", "?toc=00:1", "?toc=0:01",
                "?toc=0:300:300", "?toc=0:300:299", "?toc=150:450:751", "?toc=0:+1", "?toc=0:-1", "?toc=0:450001",
                "?toc=0:9999999999", "?toc=0:1%3A2", "?toc=0:%31", "?toc=0:%EF%BC%91", "?toc=0:1&toc=0:1",
                "?toc=0:1&discId=x", "?toc=0:1&version=1", "?toc=0:1&url=https://invalid.test/", "?toc=https://invalid.test/"
            )
            for (suffix in invalid) ServerTest.call("GET", "/v2/ctdb$suffix", ServerTest.A, "", 400, "INVALID")
            ServerTest.call("GET", "/v2/ctdb?toc=" + "1".repeat(1000), ServerTest.A, "", 413, "TOO_LARGE")
            val tracks = (0 until 99).joinToString(":")
            ServerTest.call("GET", "/v2/ctdb?toc=$tracks:99:100", ServerTest.A, "", 400, "INVALID")
            check(calls.get() == 0, "untrusted request reached snapshot")
            check(xml("/v2/ctdb?toc=$tracks:450000", "a", true) == "$XML</ctdb>", "complete mirror miss")
            xml("/v2/ctdb?toc=0:1", "a", true)
            check(calls.get() == 2, "valid min/max layout not looked up")
        }
        ServerTest.start(root, null, 1, source).use {
            lookup(CT, 200, "NOT_AUTHORIZED")
            ServerTest.call("GET", V2, ServerTest.A, "", 429, "LIMIT")
            ServerTest.call("GET", V2, ServerTest.B, "", 200, "</ctdb>")
            check(calls.get() == 3, "v2 did not share v1 auth quota")
        }
    }

    private fun snapshotV2(root: Path) {
        val state = root.resolve("readonly-v2")
        val crcs = mutableListOf(0x01234567, -1)
        val first = CtdbSnapshot.Entry(17, TOC, 0xe4271471.toInt(), 68, crcs, null, null, null)
        val second = CtdbSnapshot.Entry(18, TOC, 0xe4271471.toInt(), 8, null, null, null, null)
        val equalFirst = CtdbSnapshot.Entry(17, TOC, 0xe4271471.toInt(), 68, listOf(0x01234567, -1), null, null, null)
        // Both the repeated instance and a separately constructed equal entry must collapse into one XML row.
        val entries = mutableListOf(first, second, first, equalFirst)
        val snapshot = CtdbSnapshot("demo-1", true, TOCID, entries)
        entries.clear()
        crcs.clear()
        val expected = CtdbSnapshot("demo-1", true, TOCID, listOf(equalFirst, second, equalFirst, equalFirst))
        check(snapshot == expected && snapshot.hashCode() == expected.hashCode(), "mutable input changed snapshot or track CRCs")
        val calls = AtomicInteger()
        ServerTest.start(state, { disc -> Server.Reply(disc, emptyList()) }, 20) { id ->
            check(id == TOCID, "fixture must receive the canonical TOCID")
            when (calls.incrementAndGet()) {
                1 -> snapshot
                2 -> CtdbSnapshot("demo-2", false, id, listOf(
                    CtdbSnapshot.Entry(17, TOC, 0xe4271471.toInt(), 69, null, 5880, 8, "AAAAAAAAAAAAAAAAAAAAAA==")
                ))
                else -> CtdbSnapshot("demo-3", false, id, emptyList())
            }
        }.use {
            lookup(CT, 200, EMPTY)
            val body = xml(V2, "demo-1", true)
            check(
                body == XML + """<entry id="17" toc="0:300:601" crc32="e4271471" confidence="68" trackcrcs="01234567 ffffffff"/>""" +
                    """<entry id="18" toc="0:300:601" crc32="e4271471" confidence="8"/></ctdb>""",
                "wrong 68/76 and 8/76 fixture: $body"
            )
            check(
                xml(V2, "demo-2", false) == XML + """<entry id="17" toc="0:300:601" crc32="e4271471" confidence="69" """ +
                    """stride="5880" npar="8" syndrome="AAAAAAAAAAAAAAAAAAAAAA=="/></ctdb>""",
                "stale snapshot or lost evidence"
            )
            check(xml(V2, "demo-3", false) == "$XML</ctdb>", "partial mirror miss")
            lookup(CT, 200, EMPTY)
            ServerTest.post("uploads", CT, 404, "NOT_FOUND")
            ServerTest.post("submissions", CT, 404, "NOT_FOUND")
            check(calls.get() == 3, "unexpected snapshot access")
        }
        check(Files.notExists(state), "snapshot route wrote state")
    }

    private fun errorV2(route: String, code: Int, status: String) {
        val response = ServerTest.send("GET", route, ServerTest.A, "")
        check(
            response.statusCode() == code && response.body() == Server.status(2, status) &&
                response.headers().allValues("Cache-Control") == listOf("no-store") &&
                response.headers().allValues("X-Open2352-Snapshot").isEmpty() &&
                response.headers().allValues("X-Open2352-Complete").isEmpty(),
            "expected $code $status, got ${response.statusCode()} (length ${response.body().length})"
        )
        ServerTest.checks++
    }

    private fun invalidV2(root: Path) {
        val valid = CtdbSnapshot.Entry(17, TOC, 0, 1, null, null, null, null)
        val bad = listOf(
            CtdbSnapshot.Source { CtdbSnapshot("a", true, "other", emptyList()) },
            CtdbSnapshot.Source { id -> CtdbSnapshot(null, true, id, emptyList()) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("a", true, id, null) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("", true, id, emptyList()) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("a".repeat(65), true, id, emptyList()) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("a\r\nX-Bad: 1", true, id, emptyList()) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("a", true, id, listOf(valid, CtdbSnapshot.Entry(17, TOC, 0, 2, null, null, null, null))) },
            CtdbSnapshot.Source { id -> CtdbSnapshot("a", true, id, listOf(valid, CtdbSnapshot.Entry(17, TOC, 0, 1, listOf(0, 1), null, null, null))) }
        )
        val next = bad.iterator()
        ServerTest.start(root, null, 20) { id -> if (id == TOCID) next.next().find(id) else otherDisc(id) }.use {
            repeat(bad.size) {
                errorV2(V2, 502, "BAD_REFERENCE")
                ServerTest.call("GET", OTHER_V2, ServerTest.B, "", 200, "<entry id=\"42\"")
            }
        }
        val entries = listOf(
            CtdbSnapshot.Entry(18, "150:450:751", 0, 1, null, null, null, null), // same relative TOCID
            CtdbSnapshot.Entry(18, "0:601", 0, 1, null, null, null, null),
            CtdbSnapshot.Entry(18, "0:300:602", 0, 1, null, null, null, null),
            CtdbSnapshot.Entry(0, TOC, 0, 1, null, null, null, null),
            CtdbSnapshot.Entry(18, TOC, 0, 0, null, null, null, null),
            CtdbSnapshot.Entry(18, TOC, 0, 1, listOf(0), null, null, null),
            CtdbSnapshot.Entry(18, TOC, 0, 1, listOf(0, 1, 2), null, null, null),
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, 0, null, null),
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, null, -1, null),
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, null, null, "AAA="),
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, null, 1, "AAB="), // noncanonical padding bits
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, null, 1, "\" hasparity=\"x"),
            CtdbSnapshot.Entry(18, TOC, 0, 1, null, null, Int.MAX_VALUE, "AAA=")
        )
        val rows = entries.iterator()
        ServerTest.start(root, null, 20) { id ->
            if (id == TOCID) CtdbSnapshot("a", false, id, listOf(valid, rows.next())) else otherDisc(id)
        }.use {
            repeat(entries.size) { errorV2(V2, 502, "BAD_REFERENCE") }
            xml(OTHER_V2, "other", true)
        }
    }

    private fun limitsV2(root: Path) {
        val version = "a_B-0.Z1".repeat(8)
        val calls = AtomicInteger()
        ServerTest.start(root, null, 10) { id ->
            if (id != TOCID) return@start otherDisc(id)
            val n = calls.incrementAndGet()
            val records = List(254 + n) { i ->
                CtdbSnapshot.Entry(
                    Long.MAX_VALUE - i, TOC, Int.MIN_VALUE, Int.MAX_VALUE, listOf(0, Int.MAX_VALUE), null, 64,
                    Base64.getEncoder().encodeToString(ByteArray(128))
                )
            }
            CtdbSnapshot(version, true, id, records)
        }.use {
            for (n in listOf(255, 256)) {
                val body = xml(V2, version, true)
                check(
                    body.split("<entry ").size == n + 1 && "crc32=\"80000000\"" in body && "trackcrcs=\"00000000 7fffffff\"" in body,
                    "wrong signed CRC or count"
                )
            }
            errorV2(V2, 413, "TOO_LARGE")
            xml(OTHER_V2, "other", true)
            errorV2(V2, 413, "TOO_LARGE")
            errorV2(V2, 413, "TOO_LARGE")
            ServerTest.call("GET", OTHER_V2, ServerTest.B, "", 200, "<entry id=\"42\"")
        }
        ServerTest.start(root, null, 10) { id ->
            CtdbSnapshot(version, true, id, listOf(
                CtdbSnapshot.Entry(1, TOC, 0, 1, null, 5880, 65, Base64.getEncoder().encodeToString(ByteArray(130)))
            ))
        }.use {
            errorV2(V2, 413, "TOO_LARGE")
        }
        val toc = "0:" + (100000 until 100099).joinToString(":")
        val width = AtomicInteger(4)
        ServerTest.start(root, null, 10) { id ->
            if (id == TOCID) return@start CtdbSnapshot("healthy", true, id, emptyList())
            // 237 maximal TOCs and 99 CRCs each. Vary only the final confidence by one digit.
            val records = (1..237).map { i ->
                val confidence = when {
                    i <= 167 -> Int.MAX_VALUE
                    i < 237 -> 1
                    else -> "1".repeat(width.getAndIncrement()).toInt()
                }
                CtdbSnapshot.Entry(i.toLong(), toc, -1, confidence, List(99) { 0 }, null, null, null)
            }
            CtdbSnapshot(version, true, id, records)
        }.use {
            val route = "/v2/ctdb?toc=$toc"
            for (length in listOf(384 * 1024 - 1, 384 * 1024)) {
                check(xml(route, version, true).length == length, "incorrect boundary fixture")
            }
            errorV2(route, 413, "TOO_LARGE")
            errorV2(route, 413, "TOO_LARGE")
            xml(V2, "healthy", true)
        }
    }

    private fun failuresV2(root: Path) {
        val calls = AtomicInteger()
        ServerTest.start(root, null, 20) { id ->
            when (calls.incrementAndGet()) {
                1 -> throw IllegalStateException("publishing")
                2 -> throw IOException("locked")
                3 -> throw IOException("damaged")
                4 -> throw NoSuchFileException("missing")
                5 -> throw AccessDeniedException("private")
                6 -> throw IllegalArgumentException("incompatible schema")
                7 -> null
                else -> CtdbSnapshot("restored", true, id, emptyList())
            }
        }.use {
            repeat(7) { n ->
                errorV2(V2, 503, "UPSTREAM_UNAVAILABLE")
                ServerTest.now.addAndGet(minOf(1000L shl n, 60_000L) - 1)
                errorV2(OTHER_V2, 503, "UPSTREAM_BACKOFF")
                ServerTest.now.incrementAndGet()
            }
            xml(V2, "restored", true)
            check(calls.get() == 8, "unexpected retry or stale response")
        }
        val release = CountDownLatch(1)
        val started = CompletableFuture<Thread>()
        ServerTest.start(root, { disc -> Server.Reply(disc, emptyList()) }, 10) { id ->
            if (id != TOCID) return@start otherDisc(id)
            started.complete(Thread.currentThread())
            try {
                release.await(4, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                release.await(4, TimeUnit.SECONDS)
            }
            CtdbSnapshot("late", true, id, emptyList())
        }.use {
            val first = FutureTask { ServerTest.call("GET", V2, ServerTest.A, "", 504, "UPSTREAM_TIMEOUT") }
            Thread.startVirtualThread(first)
            try {
                val active = started.get(2, TimeUnit.SECONDS)
                lookup(CT, 200, EMPTY) // v1 remains independent of the blocked snapshot
                errorV2(OTHER_V2, 503, "UPSTREAM_BUSY")
                first.get(4, TimeUnit.SECONDS)
                errorV2(OTHER_V2, 503, "UPSTREAM_BACKOFF")
                ServerTest.now.addAndGet(1000)
                errorV2(OTHER_V2, 503, "UPSTREAM_BUSY") // still draining after backoff
                release.countDown()
                active.join(1000)
                xml(OTHER_V2, "other", true)
            } finally {
                release.countDown()
            }
        }
    }

    fun run(root: Path) {
        failuresV2(root)
        invalidV2(root)
        limitsV2(root)
        unconfiguredV2(root)
        requestsV2(root)
        snapshotV2(root)
        rejectedRequests(root)
        rejectLegacyDisc()
        identity(root)
        records(root)
        multipleRecords(root)
        cache(root)
        failure(root)
        timeout(root)
        capabilities(root)
    }

    private fun rejectedRequests(root: Path) {
        val calls = AtomicInteger()
        ServerTest.start(root, { disc ->
            calls.incrementAndGet()
            Server.Reply(disc, emptyList())
        }, 20).use {
            lookup(ServerTest.LEGACY, 400, "INVALID")
            lookup(CT.replace("CTDB", "ACCURATE_RIP"), 400, "INVALID")
            lookup(CT.replace("CTDB", "OTHER"), 400, "INVALID")
            lookup(CT.replace("{", "{\"database\":\"ACCURATE_RIP\","), 400, "INVALID")
            lookup(CT.replace("601", "600"), 400, "INVALID")
            lookup(CT.replace("0,300,601", "0,0,601"), 400, "INVALID")
            check(calls.get() == 0, "rejected request reached the fixture")
            lookup(CT, 200, EMPTY)
            lookup(ServerTest.LEGACY, 400, "INVALID")
            lookup(CT.replace("CTDB", "ACCURATE_RIP"), 400, "INVALID")
            lookup(CT, 200, EMPTY)
            check(calls.get() == 1, "legacy replay reached the fixture or disturbed the CTDB cache")
        }
    }

    private fun rejectLegacyDisc() {
        val calls = AtomicInteger()
        val fixture = Server.Lookup { disc ->
            calls.incrementAndGet()
            Server.Reply(disc, emptyList())
        }
        val legacy = Server.Disc(1, "ACCURATE_RIP", TOCID, listOf(0, 300, 601))
        for (proxy in listOf(LookupProxy(fixture, ServerTest.now::get), LookupProxy(null, ServerTest.now::get))) {
            try {
                proxy.lookup(legacy)
                throw AssertionError("legacy disc reached lookup; fixture calls=$calls")
            } catch (_: IllegalArgumentException) {
                check(calls.get() == 0, "legacy disc reached the fixture before rejection")
            }
        }
    }

    private fun identity(root: Path) {
        val wrongDiscs = listOf(
            Server.Disc(2, "CTDB", TOCID, listOf(0, 300, 601)),
            Server.Disc(1, "ACCURATE_RIP", TOCID, listOf(0, 300, 601)),
            Server.Disc(1, "CTDB", "wrong", listOf(0, 300, 601)),
            Server.Disc(1, "CTDB", TOCID, listOf(150, 450, 751))
        )
        for (wrong in wrongDiscs) {
            ServerTest.start(root, { Server.Reply(wrong, emptyList()) }, 10).use {
                lookup(CT, 502, "BAD_REFERENCE")
            }
        }
    }

    private fun records(root: Path) {
        val invalid = listOf(
            null, Server.Reference(0, null, 1, 0, 0),
            Server.Reference(0, "0000000x", 1, 0, 0), Server.Reference(0, "-1", 1, 0, 0),
            Server.Reference(0, "00000000", 1, -1, 0), Server.Reference(0, "00000000", 1, 0, 100001),
            Server.Reference(0, "00000000", 1, 0, Int.MIN_VALUE), Server.Reference(0, "00000000", 0, 0, 0),
            Server.Reference(1, "00000000", 1, 0, 0), Server.Reference(0, "00000000", 2, 0, 0)
        )
        val valid = Server.Reference(0, "12345678", 1, Int.MAX_VALUE, -100000)
        val next = invalid.iterator()
        ServerTest.start(root, { disc ->
            Server.Reply(disc, if (next.hasNext()) listOf(valid, next.next()) else List(1024) { valid })
        }, 20).use {
            for (ref in invalid) {
                check(lookup(CT, 502, "BAD_REFERENCE") == Server.status("BAD_REFERENCE"), "partial result leaked: $ref")
                ServerTest.now.addAndGet(60_000)
            }
            val max = lookup(CT, 200, "\"status\":\"OK\"")
            check(max.length <= 128 * 1024 && max.split("\"track\":0").size == 1025, "Android record or response limit")
        }
    }

    private fun multipleRecords(root: Path) {
        // v1 only carries eight hex digits, not a signed number or a source record ID.
        val hex = HexFormat.of()
        val calls = AtomicInteger()
        ServerTest.start(root, { disc ->
            Server.Reply(disc, listOf(
                Server.Reference(0, hex.toHexDigits(Int.MIN_VALUE), 1, calls.incrementAndGet(), 0),
                Server.Reference(0, hex.toHexDigits(Int.MIN_VALUE), 1, 7, -1),
                Server.Reference(0, hex.toHexDigits(-1), 1, 0, 100000),
                Server.Reference(0, hex.toHexDigits(0), 1, 3, 1),
                Server.Reference(0, hex.toHexDigits(Int.MAX_VALUE), 1, 9, 0)
            ))
        }, 10).use {
            val expected = """{"version":1,"database":"CTDB","status":"OK","records":[""" +
                """{"track":0,"checksum":"80000000","version":1,"confidence":1,"offset":0},""" +
                """{"track":0,"checksum":"80000000","version":1,"confidence":7,"offset":-1},""" +
                """{"track":0,"checksum":"ffffffff","version":1,"confidence":0,"offset":100000},""" +
                """{"track":0,"checksum":"00000000","version":1,"confidence":3,"offset":1},""" +
                """{"track":0,"checksum":"7fffffff","version":1,"confidence":9,"offset":0}]}"""
            lookup(CT, 200, expected)
            lookup(CT, 200, expected)
            ServerTest.now.addAndGet(300_000)
            lookup(CT, 200, expected.replace("\"confidence\":1,", "\"confidence\":2,"))
            check(calls.get() == 2, "confidence refresh must follow the positive TTL")
        }
    }

    private fun cache(root: Path) {
        val toc = mutableListOf(0, 300, 601)
        val key = Server.Disc(1, "CTDB", TOCID, toc)
        val hits = AtomicInteger()
        val proxy = LookupProxy({ disc ->
            hits.incrementAndGet()
            Server.Reply(disc, emptyList())
        }, ServerTest.now::get)
        check(proxy.lookup(key) == EMPTY, "unexpected initial cache response")
        toc.clear()
        val sameDisc = Server.Disc(1, "CTDB", TOCID, listOf(0, 300, 601))
        check(key.toc == sameDisc.toc && proxy.lookup(sameDisc) == EMPTY && hits.get() == 1, "mutable TOC changed cache key")

        val calls = AtomicInteger()
        ServerTest.start(root, { disc ->
            calls.incrementAndGet()
            val start = disc.toc.first()
            Server.Reply(disc, if (start == 75) emptyList() else listOf(Server.Reference(0, "e4271471", 1, 3, start)))
        }, 200).use {
            lookup(CT, 200, "\"offset\":0")
            lookup(shifted(150), 200, "\"offset\":150")
            lookup(CT.replace(",", ", "), 200, "\"offset\":0")
            check(calls.get() == 2, "cache must use the entire parsed TOC, not ID or raw body; calls=$calls")
            ServerTest.call("POST", "lookup", "unknown", CT, 401, "UNAUTHORIZED")
            lookup(CT.replace("version\":1", "version\":2"), 400, "INVALID")
            lookup(CT.replace("601", "600"), 400, "INVALID")
            check(lookup(shifted(75), 200, EMPTY) == EMPTY, "noncanonical empty reply")
            ServerTest.now.addAndGet(59_999)
            lookup(shifted(75), 200, EMPTY)
            check(calls.get() == 3, "miss not cached or invalid request forwarded")
            ServerTest.now.incrementAndGet()
            lookup(shifted(75), 200, EMPTY)
            check(calls.get() == 4, "negative cache did not expire")
            ServerTest.now.addAndGet(239_999)
            lookup(CT, 200, "\"offset\":0")
            check(calls.get() == 4, "positive cache expired early")
            ServerTest.now.incrementAndGet()
            lookup(CT, 200, "\"offset\":0")
            check(calls.get() == 5, "positive TTL must not slide on hit")
            for (i in 1..32) lookup(shifted(i), 200, "\"offset\":$i}")
            lookup(CT, 200, "\"offset\":0")
            check(calls.get() == 38, "cache not bounded to 32 layouts")
        }
    }

    private fun failure(root: Path) {
        ServerTest.start(root, { null }, 1).use {
            check(lookup(CT, 502, "BAD_REFERENCE") == Server.status("BAD_REFERENCE"), "noncanonical null lookup reply")
        }

        val calls = AtomicInteger()
        ServerTest.start(root, { disc ->
            if (disc.toc.first() == 150) return@start Server.Reply(disc, emptyList())
            val records = when (calls.incrementAndGet()) {
                1 -> throw IllegalStateException("do not expose upstream diagnostics")
                2 -> null
                3 -> List(1025) { Server.Reference(0, "00000000", 1, 0, 0) }
                else -> listOf(Server.Reference(0, "FFFFFFFF", 1, Int.MAX_VALUE, -100000))
            }
            Server.Reply(disc, records)
        }, 30).use {
            lookup(shifted(150), 200, EMPTY)
            check(lookup(CT, 503, "UPSTREAM_UNAVAILABLE") == Server.status("UPSTREAM_UNAVAILABLE"), "fixture diagnostics leaked")
            ServerTest.now.addAndGet(999)
            lookup(shifted(1), 503, "UPSTREAM_BACKOFF")
            lookup(shifted(150), 200, EMPTY)
            lookup(ServerTest.LEGACY, 400, "INVALID")
            ServerTest.now.incrementAndGet()
            lookup(CT, 502, "BAD_REFERENCE")
            ServerTest.now.addAndGet(1999)
            lookup(CT, 503, "UPSTREAM_BACKOFF")
            ServerTest.now.incrementAndGet()
            lookup(CT, 502, "BAD_REFERENCE")
            ServerTest.now.addAndGet(4000)
            val canonical = """{"version":1,"database":"CTDB","status":"OK","records":[{"track":0,"checksum":"FFFFFFFF","version":1,"confidence":2147483647,"offset":-100000}]}"""
            check(lookup(CT, 200, canonical) == canonical && calls.get() == 4, "unexpected retry or noncanonical reply")
        }
    }

    private fun timeout(root: Path) {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val calls = AtomicInteger()
        val worker = CompletableFuture<Thread>()
        ServerTest.start(root, { disc ->
            if (calls.incrementAndGet() == 1) {
                worker.complete(Thread.currentThread())
                try {
                    release.await(4, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    // A timed-out adapter may still be unwinding after backoff expires.
                    release.await(4, TimeUnit.SECONDS)
                }
            }
            Server.Reply(disc, emptyList())
        }, 30).use {
            val first = FutureTask { lookup(CT, 504, "UPSTREAM_TIMEOUT") }
            Thread.startVirtualThread(first)
            try {
                val active = worker.get(2, TimeUnit.SECONDS)
                lookup(shifted(1), 503, "UPSTREAM_BUSY")
                lookup(ServerTest.LEGACY, 400, "INVALID")
                first.get(4, TimeUnit.SECONDS)
                check(interrupted.await(1, TimeUnit.SECONDS), "timeout did not cancel upstream")
                lookup(CT, 503, "UPSTREAM_BACKOFF")
                ServerTest.now.addAndGet(1000)
                lookup(CT, 503, "UPSTREAM_BUSY")
                release.countDown()
                active.join(1000)
                lookup(CT, 200, "NO_REFERENCE")
                check(calls.get() == 2, "late result was cached or excess calls were admitted")
            } finally {
                release.countDown()
            }
        }
    }

    private fun rejectedCredentials(method: String, route: String, body: String) {
        denied(method, route, body, emptyList())
        denied(method, route, body, listOf("Bearer unknown"))
        denied(method, route, body, listOf("Basic ${ServerTest.A}"))
        denied(method, route, body, listOf("Bearer ${ServerTest.A}", "Bearer ${ServerTest.B}"))
    }

    private fun denied(method: String, route: String, body: String, credentials: List<String>) {
        val headers = credentials.flatMap { listOf("Authorization", it) }.toTypedArray()
        val response = ServerTest.send(method, route, null, body, *headers)
        check(response.request().headers().allValues("Authorization") == credentials, "wrong test authorization headers")
        val version = if (route.startsWith("/v2/")) 2 else 1
        check(
            response.statusCode() == 401 && response.body() == """{"version":$version,"status":"UNAUTHORIZED"}""" &&
                response.headers().allValues("WWW-Authenticate") == listOf("Bearer"),
            "unexpected authentication reply on $route"
        )
        ServerTest.checks++
    }

    private fun capabilities(root: Path) {
        for (enabled in listOf(false, true)) {
            val calls = AtomicInteger()
            val fixture = Server.Lookup { q ->
                calls.incrementAndGet()
                Server.Reply(q, emptyList())
            }
            val state = root.resolve(if (enabled) "mock-capabilities" else "offline-capabilities")
            ServerTest.start(state, if (enabled) fixture else null, 20).use {
                rejectedCredentials("GET", "capabilities", "")
                rejectedCredentials("POST", "lookup", CT)
                val mode = if (enabled) "LOCAL_MOCK" else "NOT_AUTHORIZED"
                val response = ServerTest.call(
                    "GET", "capabilities", ServerTest.A, "", 200, "\"production\":false,\"repair\":false,\"submission\":false"
                )
                check(
                    """"lookup":{"CTDB":"$mode"}""" in response && "ACCURATE_RIP" !in response,
                    "expected CTDB-only capabilities: $response"
                )
                check(calls.get() == 0, "authentication or discovery reached the fixture")
                lookup(CT, 200, if (enabled) EMPTY else "NOT_AUTHORIZED")
                rejectedCredentials("POST", "lookup", CT)
                check(calls.get() == (if (enabled) 1 else 0), "unexpected fixture access")
            }
            check(Files.notExists(state), "authentication or discovery created session state")
        }
    }
}

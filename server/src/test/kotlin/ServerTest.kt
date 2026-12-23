// SPDX-License-Identifier: Apache-2.0
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.atomic.AtomicLong

internal object ServerTest {
    val A = "a".repeat(32)
    val B = "b".repeat(32)
    const val CT = """{"database":"CTDB","discId":"j6moIJ7BQ.UbkFim8VxSJQR3110-","toc":[0,300,601],"version":1}"""
    const val LEGACY = """{"database":"ACCURATE_RIP","discId":"003-00000708-00001771-09000c03","toc":[0,300,600,900],"version":1}"""
    val now = AtomicLong(1700000000000L)
    val client: HttpClient = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
    lateinit var base: String
    var checks = 0

    private fun sha(data: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.toByteArray(UTF_8)))

    fun send(method: String, route: String, token: String?, body: String, vararg headers: String): HttpResponse<String> {
        val url = if (route.startsWith("/v2/")) base.replace("/v1/", "") + route else base + route
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
        if (token != null) request.header("Authorization", "Bearer $token")
        if (headers.isNotEmpty()) request.headers(*headers)
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun call(
        method: String, route: String, token: String?, body: String, code: Int, expected: String, vararg headers: String
    ): String {
        val response = send(method, route, token, body, *headers)
        if (response.statusCode() != code || expected !in response.body()) {
            throw AssertionError("$route expected $code $expected, got $response")
        }
        checks++
        return response.body()
    }

    fun post(path: String, data: String, code: Int, expected: String): String =
        call("POST", path, A, data, code, expected)

    private fun Server.withBase(): Server {
        base = "http://127.0.0.1:${port()}/v1/"
        return this
    }

    fun start(root: Path, lookup: Server.Lookup?, limit: Int): Server =
        Server(root, 0, setOf(A, B), now::get, lookup, limit).withBase()

    fun start(root: Path, lookup: Server.Lookup?, limit: Int, snapshots: CtdbSnapshot.Source): Server =
        Server(root, 0, setOf(A, B), now::get, lookup, limit, null, snapshots).withBase()

    private fun lookup(root: Path) {
        start(root, null, 5).use {
            call("POST", "lookup", "unknown", CT, 401, "UNAUTHORIZED")
            post("lookup", CT, 200, "\"status\":\"NOT_AUTHORIZED\",\"records\":[]")
            post("lookup", CT.replace("300,", "301,"), 400, "INVALID")
            post("lookup", CT.replace("300,", "601,"), 400, "INVALID")
            post("lookup", CT.replace("{", "{\"version\":1,"), 400, "INVALID")
            post("lookup", "x".repeat(17000), 413, "TOO_LARGE")
            post("lookup", CT, 429, "LIMIT")
            call("POST", "lookup", B, CT, 200, "NOT_AUTHORIZED")
            call("POST", "lookup", B, LEGACY, 400, "INVALID")
        }
        start(root, { q -> Server.Reply(q, listOf(Server.Reference(0, "e4271471", 1, 3, 0))) }, 10).use {
            post("lookup", CT, 200, "\"track\":0")
            post("lookup", CT.replace("0,300,601", "150,450,751"), 200, "\"track\":0")
            post("lookup", CT.replace("601", "600"), 400, "INVALID")
            val longer = CT.replace("j6moIJ7BQ.UbkFim8VxSJQR3110-", "VukMWWItblELRM.CEFpXxw0FlME-")
                .replace("0,300,601", "0,11413,25024,45713,55220")
            post("lookup", longer, 200, "\"track\":0")
        }
        start(root, { q -> Server.Reply(q, listOf(Server.Reference(1, "abcdef12", 1, 1, 0))) }, 10).use {
            post("lookup", CT, 502, "BAD_REFERENCE")
        }
        start(root, { q -> Server.Reply(q, emptyList()) }, 10).use {
            post("lookup", CT, 200, "NO_REFERENCE")
            post("lookup", CT.replace("{", "{\"url\":\"x\","), 400, "INVALID")
        }
    }

    fun manifest(job: String, hash: String): String =
        """{"version":1,"jobId":"$job","purpose":"CTDB_REPAIR","consent":true,"size":8,"sha256":"$hash","manifestSha256":"${"a".repeat(64)}"}"""

    fun session(manifest: String): String {
        val result = post("uploads", manifest, 200, "UPLOADING")
        return "uploads/" + result.split("\"id\":\"")[1].split('"')[0]
    }

    private fun put(path: String, offset: Int, data: String, code: Int, expected: String) {
        call("PUT", path, A, data, code, expected, "Upload-Offset", offset.toString(), "X-Chunk-SHA256", sha(data))
    }

    fun await(path: String, status: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        do {
            if (status in call("GET", path, A, "", 200, "status")) return
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        throw AssertionError(status)
    }

    private fun startExperiment(root: Path): Server =
        Server(root, 0, setOf(A, B), now::get, null, 1000, emptyMap()).withBase()

    private fun readOnly(root: Path) {
        for (mock in listOf(false, true)) {
            val state = root.resolve(if (mock) "mock-state" else "state")
            val fixture = if (mock) Server.Lookup { q -> Server.Reply(q, emptyList()) } else null
            start(state, fixture, 20).use { server ->
                post("lookup", CT, 200, if (mock) "NO_REFERENCE" else "NOT_AUTHORIZED")
                post("lookup", LEGACY, 400, "INVALID")
                post("uploads", manifest("disabled", sha("abcdefgh")), 404, "NOT_FOUND")
                val path = "uploads/" + "a".repeat(64)
                put(path, 0, "abcd", 404, "NOT_FOUND")
                call("GET", path, A, "", 404, "NOT_FOUND")
                call("GET", "$path/result", A, "", 404, "NOT_FOUND")
                call("DELETE", path, A, "", 404, "NOT_FOUND")
                post("submissions", submission(CT), 404, "NOT_FOUND")
                post("submissions", submission(LEGACY), 404, "NOT_FOUND")
                server.cleanup()
            }
            Files.list(root).use { files ->
                if (files.findAny().isPresent) throw AssertionError("read-only server wrote session state; mock=$mock")
            }
        }
    }

    private fun startupLog(state: Path, lookup: Server.Lookup?): String {
        val output = ByteArrayOutputStream()
        val previous = System.err
        PrintStream(output, true, UTF_8).use { capture ->
            System.setErr(capture)
            try {
                start(state, lookup, 20).use { server ->
                    server.cleanup()
                    post("lookup", CT, 200, if (lookup == null) "NOT_AUTHORIZED" else "NO_REFERENCE")
                }
            } finally {
                System.setErr(previous)
            }
        }
        return output.toString(UTF_8)
    }

    private fun legacyState(root: Path) {
        val state = root.resolve("legacy-state")
        if (startupLog(state, null).isNotEmpty() || Files.exists(state)) throw AssertionError("unexpected state on fresh install")
        val other = Files.createDirectory(root.resolve("other-state"))
        val unrelated = Files.writeString(other.resolve("notes.state"), "unrelated")
        if (startupLog(other, null).isNotEmpty() || Files.readString(unrelated) != "unrelated") {
            throw AssertionError("unrelated file treated as an upload")
        }
        if ("manual" !in startupLog(unrelated, null) || Files.readString(unrelated) != "unrelated") {
            throw AssertionError("invalid state directory must warn without blocking queries")
        }
        val path = startExperiment(state).use {
            val session = session(manifest("legacy", sha("abcdefgh")))
            put(session, 0, "abcd", 200, "UPLOADING")
            session
        }
        val id = path.substring("uploads/".length)
        val meta = state.resolve("$id.state")
        val pcm = state.resolve("$id.pcm")
        val original = Files.readAllBytes(meta)
        now.addAndGet(Duration.ofHours(24).toMillis())
        val warning = startupLog(state, null)
        if (!original.contentEquals(Files.readAllBytes(meta)) || Files.readString(pcm) != "abcd") {
            throw AssertionError("read-only startup modified an expired upload")
        }
        if ("legacy" !in warning || "24-hour" !in warning || "manual" !in warning || id in warning) {
            throw AssertionError("expired upload retained without a private manual maintenance warning: $warning")
        }

        // Simulate a crash after the final checkpoint, before the worker starts.
        val queued = Properties()
        Files.newInputStream(meta).use { queued.load(it) }
        queued.setProperty("status", "QUEUED")
        queued.setProperty("offset", "8")
        queued.setProperty("expires", (now.get() + 60_000).toString())
        Files.newOutputStream(meta).use { queued.store(it, null) }
        Files.writeString(pcm, "abcdefgh")
        val checkpoint = Files.readAllBytes(meta)
        if ("manual" !in startupLog(state) { q -> Server.Reply(q, emptyList()) } ||
            !checkpoint.contentEquals(Files.readAllBytes(meta)) || Files.readString(pcm) != "abcdefgh"
        ) throw AssertionError("mock lookup resumed or changed a legacy job")
    }

    private fun legacyLinks(root: Path) {
        val state = Files.createDirectory(root.resolve("links"))
        val target = Files.writeString(root.resolve("outside"), "unrelated")
        val hardLink = Files.createLink(state.resolve("a".repeat(64) + ".pcm"), target)
        if ("manual" !in startupLog(state, null) || !Files.isSameFile(target, hardLink) || Files.readString(target) != "unrelated") {
            throw AssertionError("orphan PCM link or its target changed")
        }
        val link = state.resolve("b".repeat(64) + ".state")
        val directoryLink = root.resolve("linked-state")
        val empty = Files.createDirectory(root.resolve("empty"))
        try {
            Files.createSymbolicLink(link, target.toAbsolutePath())
            Files.createSymbolicLink(directoryLink, empty.toAbsolutePath())
        } catch (unavailable: Exception) {
            if (unavailable !is UnsupportedOperationException && unavailable !is FileSystemException) throw unavailable
            println("SKIP symbolic links: creation unavailable (${unavailable.javaClass.simpleName})")
            return
        }
        // Following the directory link would silently inspect an empty directory rather than warn.
        if ("manual" !in startupLog(state, null) || "manual" !in startupLog(directoryLink, null) ||
            !Files.isSymbolicLink(link) || !Files.isSymbolicLink(directoryLink) || Files.readString(target) != "unrelated"
        ) throw AssertionError("unsafe handling of legacy links")
    }

    private fun uploads(root: Path) {
        val m = manifest("job1", sha("abcdefgh"))
        val path = startExperiment(root).use {
            call("GET", "capabilities", A, "", 200, "\"production\":false,\"repair\":false,\"submission\":false")
            post("uploads", m.replace("true", "false"), 403, "CONSENT")
            post("uploads", m.replace("8,", "1073741828,"), 400, "INVALID")
            val path = session(m)
            if (session(m) != path) throw AssertionError("duplicate upload")
            post("uploads", m.replace("8,", "4,"), 409, "CONFLICT")
            call("GET", path, B, "", 404, "NOT_FOUND")
            call("DELETE", path, B, "", 404, "NOT_FOUND")
            call("PUT", path, B, "abcd", 404, "NOT_FOUND", "Upload-Offset", "0", "X-Chunk-SHA256", sha("abcd"))
            call("PUT", path, A, "abcd", 422, "DIGEST", "Upload-Offset", "0", "X-Chunk-SHA256", sha("bcde"))
            put(path, 1, "abcd", 409, "CONFLICT")
            put(path, 0, "abcd", 200, "\"offset\":4")
            path
        }
        startExperiment(root).use { server ->
            call("GET", path, A, "", 200, "\"offset\":4")
            put(path, 4, "efghi", 409, "CONFLICT")
            put(path, 4, "efgh", 200, "QUEUED")
            await(path, "NOT_AUTHORIZED")
            val bad = session(manifest("job2", sha("xxxxxxxx")))
            put(bad, 0, "abcdefgh", 200, "QUEUED")
            await(bad, "DIGEST_MISMATCH")
            val cancelled = session(manifest("job3", sha("abcdefgh")))
            put(cancelled, 0, "abcd", 200, "UPLOADING")
            call("DELETE", cancelled, A, "", 200, "CANCELLED")
            put(cancelled, 4, "efgh", 409, "CONFLICT")
            val expired = session(manifest("job4", sha("abcdefgh")))
            put(expired, 0, "abcd", 200, "UPLOADING")
            now.addAndGet(Duration.ofHours(24).toMillis())
            server.cleanup()
            call("GET", expired, A, "", 404, "NOT_FOUND")
            Files.walk(root).use { files ->
                if (files.anyMatch { it.toString().endsWith(".pcm") }) throw AssertionError("retained audio")
            }
        }
    }

    private fun submission(disc: String): String = disc.dropLast(1) +
        ""","key":"test1","consent":true,"source":"ORIGINAL","quality":"SECURE","complete":true,"offset":0,"payloadSha256":"${sha("payload")}"}"""

    private fun submissions(root: Path) {
        val body = submission(CT)
        val legacy = submission(LEGACY)
        val result = startExperiment(root).use {
            post("submissions", legacy, 400, "INVALID")
            post("submissions", body.replace("CTDB", "ACCURATE_RIP"), 400, "INVALID")
            post("submissions", body.replace("true", "false"), 403, "CONSENT")
            post("submissions", body.replace("ORIGINAL", "REPAIRED"), 403, "INELIGIBLE")
            post("submissions", body.replace("SECURE", "FAST"), 403, "INELIGIBLE")
            post("submissions", body.replace("complete\":true", "complete\":false"), 403, "INELIGIBLE")
            post("submissions", body.replace("offset\":0", "offset\":null"), 400, "INVALID")
            post("submissions", body, 200, "NOT_AUTHORIZED")
        }
        startExperiment(root).use {
            post("submissions", legacy, 400, "INVALID")
            if (result != post("submissions", body, 200, "NOT_AUTHORIZED")) throw AssertionError("receipt")
            post("submissions", body.replace("offset\":0", "offset\":1"), 409, "CONFLICT")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val root = Files.createTempDirectory(Path.of("server/build"), "suite-")
        try {
            readOnly(root)
            lookup(root)
            LookupTest.run(root)
            uploads(root)
            submissions(root)
            legacyState(root)
            legacyLinks(root)
            println("PASS lookup, auth, read-only, legacy maintenance, limits, restart, ownership, worker, cleanup, submissions ($checks HTTP checks)")
        } finally {
            client.close()
            Files.walk(root).use { files ->
                for (file in files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file)
            }
        }
    }
}

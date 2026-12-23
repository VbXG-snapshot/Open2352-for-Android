// SPDX-License-Identifier: Apache-2.0
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.HexFormat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.LongSupplier
import java.util.regex.Pattern

internal class Server @JvmOverloads @Throws(IOException::class) constructor(
    root: Path,
    port: Int,
    tokens: Set<String>,
    private val clock: LongSupplier,
    lookup: Lookup?,
    private val limit: Int,
    // Only isolated tests supply a trust map (empty for digest/receipt experiments).
    trusted: Map<Store.Binding, CtdbWorker.Reference>? = null,
    private val snapshots: CtdbSnapshot.Source? = null
) : AutoCloseable {
    class Disc(
        @get:JvmName("version") val version: Long,
        @get:JvmName("database") val database: String?,
        @get:JvmName("discId") val discId: String?,
        toc: List<Int>
    ) {
        @get:JvmName("toc") val toc: List<Int> = java.util.List.copyOf(toc)

        override fun equals(other: Any?): Boolean = other is Disc && version == other.version &&
            database == other.database && discId == other.discId && toc == other.toc

        override fun hashCode(): Int {
            var hash = version.hashCode()
            hash = 31 * hash + database.hashCode()
            hash = 31 * hash + discId.hashCode()
            return 31 * hash + toc.hashCode()
        }
    }

    @JvmRecord
    data class Reply(val disc: Disc?, val records: List<Reference?>?)

    @JvmRecord
    data class Reference(val track: Int, val checksum: String?, val version: Int, val confidence: Int, val offset: Int) {
        fun json(): String {
            if (track != 0 || version != 1 || checksum == null || !CHECKSUM.matches(checksum) ||
                confidence < 0 || offset !in -100_000..100_000) throw Problem(502, "BAD_REFERENCE")
            return """{"track":$track,"checksum":"$checksum","version":$version,"confidence":$confidence,"offset":$offset}"""
        }
    }

    fun interface Lookup {
        @Throws(IOException::class, InterruptedException::class)
        fun find(disc: Disc): Reply?
    }

    class Problem(@JvmField val code: Int, message: String) : RuntimeException(message)

    private val http: HttpServer
    private val requests = ThreadPoolExecutor(
        4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32), ThreadPoolExecutor.AbortPolicy()
    )
    private val maintenance = Executors.newSingleThreadScheduledExecutor()
    private val owners = HashSet<String>()
    private val usage = HashMap<String, Int>()
    private var window = 0L
    private val proxy: LookupProxy
    private val store: Store?

    init {
        Request.require(trusted == null || snapshots == null) // A snapshot never enables writable experiments.
        Request.require(tokens.isNotEmpty())
        for (token in tokens) {
            Request.require(TOKEN.matches(token))
            owners.add(hash(token))
        }
        proxy = LookupProxy(lookup, clock)
        store = trusted?.let { Store(root, clock, it) }
        http = HttpServer.create(InetSocketAddress("127.0.0.1", port), 32)
        http.createContext("/", ::handle)
        http.executor = requests
        if (store != null) maintenance.scheduleWithFixedDelay(::cleanup, 0, 30, TimeUnit.SECONDS)
        else warnLegacyState(root)
        http.start()
    }

    // Names are hints, not proof of ownership. Store.sweep() would also resume queued jobs.
    private fun warnLegacyState(root: Path) {
        try {
            val attrs = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attrs.isDirectory && !attrs.isOther) {
                Files.newDirectoryStream(root) { LEGACY.matches(it.fileName.toString()) }.use { entries ->
                    if (!entries.iterator().hasNext()) return
                }
            }
        } catch (_: NoSuchFileException) {
            return
        } catch (e: Exception) {
            // An inaccessible state directory must not prevent read-only queries.
            if (e !is IOException && e !is DirectoryIteratorException && e !is SecurityException) throw e
        }
        System.err.println(
            "WARNING: Possible legacy uploads or inaccessible state directory. " +
                "Automatic 24-hour cleanup is disabled; manual review of the old state directory " +
                "(default: server/build/state) is required. Verify ownership and expiry before removal."
        )
    }

    fun port(): Int = http.address.port

    fun cleanup() {
        if (store == null) return
        try {
            store.sweep()
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
            System.err.println("Storage maintenance failed; retry scheduled")
        }
    }

    override fun close() {
        http.stop(0)
        requests.close()
        maintenance.close()
        store?.close()
    }

    @Synchronized
    private fun authenticate(headers: Headers): String {
        val minute = clock.asLong / 60_000
        if (window != minute) {
            window = minute
            usage.clear()
        }
        val auth = headers["Authorization"]?.singleOrNull()
        val owner = if (auth != null && auth.startsWith("Bearer ")) hash(auth.substring(7)) else ""
        val known = owner in owners
        val key = if (known) owner else ""
        val count = (usage[key] ?: 0) + 1
        usage[key] = count
        if (count > limit) throw Problem(429, "LIMIT")
        if (!known) throw Problem(401, "UNAUTHORIZED")
        return owner
    }

    @Throws(IOException::class)
    private fun handle(exchange: HttpExchange) {
        exchange.use {
            var code = 200
            val body = try {
                dispatch(exchange)
            } catch (p: Problem) {
                code = p.code
                p.message
            } catch (_: IllegalArgumentException) {
                code = 400
                "INVALID"
            } catch (_: IOException) {
                code = 503
                "UNAVAILABLE"
            } catch (_: RuntimeException) {
                code = 500
                "INTERNAL_ERROR"
            }
            if (body == null || exchange.responseCode != -1) return
            val text = if (code == 200) body else status(if (exchange.requestURI.toString().startsWith("/v2/")) 2 else 1, body)
            val bytes = text.toByteArray(Charsets.UTF_8)
            val headers = exchange.responseHeaders
            if (code != 200 || !headers.containsKey("Content-Type")) headers.set("Content-Type", "application/json")
            headers.set("Cache-Control", "no-store")
            if (code == 401) headers.set("WWW-Authenticate", "Bearer")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }
    }

    private fun read(exchange: HttpExchange, max: Int): ByteArray {
        val bytes = exchange.requestBody.readNBytes(max + 1)
        if (bytes.size > max) throw Problem(413, "TOO_LARGE")
        return bytes
    }

    private fun header(headers: Headers, name: String): String =
        headers[name]?.singleOrNull() ?: throw IllegalArgumentException()

    private fun postRequest(exchange: HttpExchange): Request {
        if (exchange.requestMethod != "POST") throw Problem(405, "METHOD")
        return Request(String(read(exchange, 16_384), Charsets.UTF_8))
    }

    @Throws(IOException::class)
    private fun dispatch(exchange: HttpExchange): String? {
        val headers = exchange.requestHeaders
        val owner = authenticate(headers)
        val path = exchange.requestURI.toString()
        val method = exchange.requestMethod
        if (path.startsWith("/v2/")) return snapshot(exchange)
        if (path == "/v1/capabilities" && method == "GET") {
            return """{"version":1,"production":false,"repair":false,"submission":false,"maxChunkBytes":1048576,"retentionHours":24,"lookup":${proxy.capabilities()}}"""
        }
        if (path == "/v1/lookup") {
            val req = postRequest(exchange)
            req.schema("version database discId toc")
            return proxy.lookup(req.disc())
        }
        val sessions = store ?: throw Problem(404, "NOT_FOUND")
        if (method == "GET" && RESULT.matches(path)) {
            val download = sessions.download(owner, path.split('/')[3])
            download.stream.use { stream ->
                val response = exchange.responseHeaders
                response.set("Content-Type", "application/octet-stream")
                response.set("Cache-Control", "no-store")
                response.set("X-Result-SHA256", download.sha)
                exchange.sendResponseHeaders(200, download.size)
                stream.transferTo(exchange.responseBody)
            }
            return null
        }
        if (UPLOAD.matches(path)) {
            val id = path.substringAfterLast('/')
            return when (method) {
                "GET", "DELETE" -> sessions.inspect(owner, id, method == "DELETE")
                "PUT" -> sessions.append(
                    owner, id, header(headers, "Upload-Offset").toLong(),
                    header(headers, "X-Chunk-SHA256"), read(exchange, 1_048_576)
                )
                else -> throw Problem(405, "METHOD")
            }
        }
        val req = postRequest(exchange)
        return when (path) {
            "/v1/uploads" -> sessions.create(owner, req)
            "/v1/submissions" -> sessions.submit(owner, req)
            else -> throw Problem(404, "NOT_FOUND")
        }
    }

    private fun snapshot(exchange: HttpExchange): String {
        val uri = exchange.requestURI
        if (uri.rawPath != "/v2/ctdb") throw Problem(404, "NOT_FOUND")
        if (exchange.requestMethod != "GET") throw Problem(405, "METHOD")
        if (snapshots == null) throw Problem(403, "NOT_AUTHORIZED")
        val headers = exchange.requestHeaders
        if (headers.containsKey("Transfer-Encoding") || headers.containsKey("Content-Length") &&
            header(headers, "Content-Length") != "0") throw Problem(413, "TOO_LARGE")
        val query = uri.rawQuery ?: throw IllegalArgumentException()
        Request.require(query.startsWith("toc=") && uri.rawFragment == null)
        if (query.length > 4 + 1 + 99 * 7) throw Problem(413, "TOO_LARGE")
        val snapshot = proxy.snapshot(snapshots, query.substring(4))
        val response = exchange.responseHeaders
        response.set("Content-Type", "application/xml; charset=utf-8")
        response.set("X-Open2352-Protocol", "2")
        response.set("X-Open2352-Snapshot", snapshot.version)
        response.set("X-Open2352-Complete", snapshot.complete.toString())
        return snapshot.xml
    }

    companion object {
        private val TOKEN = Regex("[A-Za-z0-9._~-]{32,128}")
        private val CHECKSUM = Regex("[0-9a-fA-F]{8}")
        private val LEGACY = Regex("""[0-9a-f]{64}\.(state|pcm|tmp|result(?:\.part)?)""")
        private val UPLOAD = Regex("/v1/uploads/[0-9a-f]{64}")
        private val RESULT = Regex("/v1/uploads/[0-9a-f]{64}/result")

        @JvmStatic
        fun digest(): MessageDigest = try {
            MessageDigest.getInstance("SHA-256")
        } catch (e: NoSuchAlgorithmException) {
            throw AssertionError(e)
        }

        @JvmStatic
        fun hash(value: String): String = HexFormat.of().formatHex(digest().digest(value.toByteArray(Charsets.UTF_8)))

        @JvmStatic
        fun status(name: String): String = status(1, name)

        @JvmStatic
        fun status(version: Int, name: String): String = """{"version":$version,"status":"$name"}"""

        @JvmStatic
        @Throws(IOException::class)
        fun main(args: Array<String>) {
            val tokens = System.getenv("OPEN2352_TOKENS")
                ?: throw IllegalArgumentException("Set OPEN2352_TOKENS (comma-separated random 32-128 character tokens)")
            val server = Server(
                Path.of("server/build/state"), 8080, java.util.Set.of(*Pattern.compile(",").split(tokens)),
                System::currentTimeMillis, null, 120
            )
            Runtime.getRuntime().addShutdownHook(Thread(server::close))
            println("Listening on http://127.0.0.1:8080/v1/ (no upstream)")
        }
    }
}

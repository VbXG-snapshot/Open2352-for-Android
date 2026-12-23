// SPDX-License-Identifier: Apache-2.0
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.LongSupplier

internal class Store @JvmOverloads @Throws(IOException::class) constructor(
    root: Path,
    private val clock: LongSupplier,
    trusted: Map<Binding, CtdbWorker.Reference> = emptyMap()
) : AutoCloseable {
    @JvmRecord
    data class Binding(val owner: String, val manifestSha256: String, val inputSha256: String)

    @JvmRecord
    data class Download(val stream: InputStream, val size: Long, val sha: String)

    private val trusted = java.util.Map.copyOf(trusted)
    private val root = Files.createDirectories(root)
    private val worker = Executors.newSingleThreadExecutor()
    private val scheduled = HashSet<String>()
    private val running = HashMap<String, Process>()

    private fun reference(p: Properties): CtdbWorker.Reference? {
        val binding = Binding(
            p.getProperty("owner") ?: return null,
            p.getProperty("manifestSha256") ?: return null,
            p.getProperty("sha256") ?: return null
        )
        return trusted[binding]
    }

    override fun close() = worker.close()

    private fun audio(id: String): Path = root.resolve("$id.pcm")
    private fun meta(id: String): Path = root.resolve("$id.state")
    private fun result(id: String): Path = root.resolve("$id.result")
    private fun conflict(): Nothing = throw Server.Problem(409, "CONFLICT")
    private fun missing(): Nothing = throw Server.Problem(404, "NOT_FOUND")

    private fun load(id: String): Properties = Properties().apply {
        Files.newInputStream(meta(id)).use { load(it) }
    }

    private fun save(id: String, p: Properties) {
        val tmp = root.resolve("$id.tmp")
        try {
            FileOutputStream(tmp.toFile()).use { out ->
                p.store(out, null)
                out.fd.sync()
            }
            Files.move(tmp, meta(id), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun Properties.number(key: String): Long = java.lang.Long.parseLong(getProperty(key))
    private fun expired(p: Properties): Boolean = clock.asLong >= p.number("expires")

    private fun owned(owner: String, id: String): Properties {
        if (!Files.exists(meta(id))) missing()
        val p = load(id)
        // Submission receipts share the directory but have no upload owner.
        if (owner != p.getProperty("owner") || expired(p)) missing()
        return p
    }

    private fun describe(id: String, p: Properties): String =
        """{"version":1,"id":"$id","status":"${p.getProperty("status")}","offset":${p.number("offset")},"expiresAt":${p.number("expires")}}"""

    @Synchronized
    @Throws(IOException::class)
    fun create(owner: String, req: Request): String {
        req.schema("version jobId purpose consent size sha256 manifestSha256")
        if (!req.yes("consent")) throw Server.Problem(403, "CONSENT_REQUIRED")
        Request.require(req.string("purpose") == "CTDB_REPAIR")
        req.hash("manifestSha256")
        val size = req.number("size")
        Request.require(size in 1L..1_073_741_824L && size % 4 == 0L)
        val id = Server.hash("$owner:${req.string("jobId")}")
        val fingerprint = Server.hash(req.canonical())
        if (Files.exists(meta(id))) {
            val existing = owned(owner, id)
            if (fingerprint != existing.getProperty("fingerprint")) conflict()
            return describe(id, existing)
        }
        val copies = if (trusted.isEmpty()) 1 else 2
        var reserved = copies * size
        var count = 0
        Files.newDirectoryStream(root, "*.state").use { files ->
            for (file in files) {
                val p = load(file.fileName.toString().substring(0, 64))
                if (++count > 255) throw Server.Problem(429, "SESSION_LIMIT")
                when (checkNotNull(p.getProperty("status"))) {
                    "UPLOADING", "QUEUED" -> reserved += copies * p.number("size")
                    "REPAIRED" -> reserved += p.number("size")
                }
            }
        }
        if (reserved > 2L * 1024 * 1024 * 1024 || Files.getFileStore(root).usableSpace < size) {
            throw Server.Problem(507, "STORAGE_LIMIT")
        }
        val p = Properties().apply {
            setProperty("owner", owner)
            setProperty("fingerprint", fingerprint)
            setProperty("sha256", req.hash("sha256"))
            setProperty("manifestSha256", req.hash("manifestSha256"))
            setProperty("size", size.toString())
            setProperty("offset", "0")
            setProperty("expires", (clock.asLong + DAY).toString())
            setProperty("status", "UPLOADING")
        }
        save(id, p)
        return describe(id, p)
    }

    @Synchronized
    @Throws(IOException::class)
    fun inspect(owner: String, id: String, delete: Boolean): String {
        val p = owned(owner, id)
        if (delete) {
            p.setProperty("status", "CANCELLED")
            save(id, p)
            purge(id)
        }
        return describe(id, p)
    }

    private fun purge(id: String) {
        running[id]?.destroyForcibly()?.onExit()?.join()
        Files.deleteIfExists(audio(id))
        Files.deleteIfExists(CtdbWorker.staging(result(id)))
        Files.deleteIfExists(result(id))
    }

    @Synchronized
    @Throws(IOException::class)
    fun download(owner: String, id: String): Download {
        val p = owned(owner, id)
        val ref = reference(p) ?: missing()
        val path = result(id)
        if (p.getProperty("status") != "REPAIRED" || !Files.isRegularFile(path) ||
            !CtdbWorker.verified(path, ref.size, ref.resultSha) || expired(p)) missing()
        return Download(Files.newInputStream(path, NOFOLLOW_LINKS), ref.size, ref.resultSha)
    }

    @Synchronized
    @Throws(IOException::class)
    fun append(owner: String, id: String, offset: Long, hash: String, chunk: ByteArray): String {
        val p = owned(owner, id)
        val size = p.number("size")
        if (p.getProperty("status") != "UPLOADING" || offset != p.number("offset") ||
            chunk.isEmpty() || chunk.size > size - offset) conflict()
        if (HexFormat.of().formatHex(Server.digest().digest(chunk)) != hash) {
            throw Server.Problem(422, "DIGEST_MISMATCH")
        }
        // Metadata commits last. A torn append past the checkpoint is overwritten on retry.
        RandomAccessFile(audio(id).toFile(), "rw").use { file ->
            if (file.length() < offset) conflict()
            file.setLength(offset)
            file.seek(offset)
            file.write(chunk)
            file.fd.sync()
        }
        val next = offset + chunk.size
        p.setProperty("offset", next.toString())
        if (next == size) p.setProperty("status", "QUEUED")
        save(id, p)
        if (next == size) enqueue(id)
        return describe(id, p)
    }

    private fun enqueue(id: String) {
        if (!scheduled.add(id)) return
        worker.execute {
            try {
                verify(id)
            } catch (e: Exception) {
                if (e !is IOException && e !is InterruptedException) throw e
                System.err.println("Worker interrupted; cleanup or retry scheduled")
            } finally {
                synchronized(this) {
                    val process = running.remove(id)
                    if (process != null && process.isAlive) process.destroyForcibly()
                    scheduled.remove(id)
                }
            }
        }
    }

    private fun verify(id: String) {
        val process: Process
        val ref: CtdbWorker.Reference?
        synchronized(this) {
            if (!Files.exists(meta(id))) return
            val p = load(id)
            if (expired(p) || p.getProperty("status") != "QUEUED") return
            ref = reference(p)?.takeIf { it.size == p.number("size") }
            Files.deleteIfExists(CtdbWorker.staging(result(id)))
            Files.deleteIfExists(result(id))
            val builder = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx32m", "-cp", System.getProperty("java.class.path")
            )
            if (ref == null) {
                builder.command().addAll(java.util.List.of("DigestWorker", p.getProperty("sha256"), p.getProperty("size")))
                builder.redirectInput(audio(id).toFile())
            } else {
                builder.command().add("CtdbWorker")
            }
            builder.environment().keys.removeIf { !it.equals("SystemRoot", ignoreCase = true) }
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            process = builder.start()
            running[id] = process
            if (ref != null) CtdbWorker.Job(audio(id), result(id), p.getProperty("sha256"), ref).send(process)
        }

        // Cancellation and expiry must be able to run while the child or result check is busy.
        if (!process.waitFor(120, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        val verified = ref != null && process.exitValue() == 0 && Files.isRegularFile(result(id)) &&
            CtdbWorker.verified(result(id), ref.size, ref.resultSha)
        synchronized(this) {
            if (!Files.exists(meta(id))) return
            val p = load(id)
            if (p.getProperty("status") != "QUEUED") return
            if (expired(p)) {
                purge(id)
                Files.delete(meta(id))
                return
            }
            val status = when (process.exitValue()) {
                0 -> when {
                    ref == null -> "NOT_AUTHORIZED"
                    verified -> "REPAIRED"
                    else -> "WORKER_FAILED"
                }
                CtdbWorker.DIGEST -> "DIGEST_MISMATCH"
                CtdbWorker.REJECT -> "REJECTED"
                CtdbWorker.UNCHANGED -> "UNCHANGED"
                else -> "WORKER_FAILED"
            }
            p.setProperty("status", status)
            save(id, p)
            if (status == "REPAIRED") Files.deleteIfExists(audio(id)) else purge(id)
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun sweep() {
        Files.newDirectoryStream(root, "*.state").use { files ->
            for (file in files) {
                val id = file.fileName.toString().substring(0, 64)
                try {
                    val p = load(id)
                    if (expired(p)) {
                        purge(id)
                        Files.delete(file)
                    } else {
                        when (checkNotNull(p.getProperty("status"))) {
                            "QUEUED" -> enqueue(id)
                            "UPLOADING" -> Unit
                            "REPAIRED" -> Files.deleteIfExists(audio(id))
                            else -> purge(id)
                        }
                    }
                } catch (e: Exception) {
                    if (e !is IOException && e !is RuntimeException) throw e
                    System.err.println("Session maintenance failed; retry scheduled")
                }
            }
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun submit(owner: String, req: Request): String {
        req.schema("version database discId toc key consent source quality complete offset payloadSha256")
        if (!req.yes("consent")) throw Server.Problem(403, "CONSENT_REQUIRED")
        val disc = req.disc()
        req.hash("payloadSha256")
        if (req.string("source") != "ORIGINAL" || req.string("quality") != "SECURE" ||
            !req.yes("complete") || req.number("offset") !in -100_000L..100_000L) {
            throw Server.Problem(403, "INELIGIBLE")
        }
        val id = Server.hash("$owner:${disc.database}:${req.string("key")}")
        val fingerprint = Server.hash(req.canonical())
        if (Files.exists(meta(id))) {
            if (fingerprint != load(id).getProperty("fingerprint")) conflict()
        } else {
            Files.list(root).use { files ->
                if (files.filter { it.toString().endsWith(".state") }.limit(256).count() >= 256) {
                    throw Server.Problem(429, "SESSION_LIMIT")
                }
            }
            val p = Properties().apply {
                setProperty("fingerprint", fingerprint)
                setProperty("status", "NOT_AUTHORIZED")
                setProperty("expires", (clock.asLong + DAY).toString())
            }
            save(id, p)
        }
        return """{"version":1,"status":"NOT_AUTHORIZED","requestId":"$id"}"""
    }

    private companion object {
        val DAY = TimeUnit.DAYS.toMillis(1)
    }
}

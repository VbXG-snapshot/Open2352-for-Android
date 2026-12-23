// SPDX-License-Identifier: Apache-2.0
import java.io.DataOutputStream
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

// CUETools 2.2.6 numerical measurements from CtdbRecoveryTest, not worker-generated expectations.
internal object ServerRepairTest {
    private const val ROW = 23520
    private const val SIZE = 601 * 2352
    private const val CRC = 0xf6ff7da5L
    private val original = ByteArray(SIZE)
    private val raw = ByteArray(8 * ROW)
    private lateinit var root: Path

    private fun check(ok: Boolean, message: String) {
        if (!ok) throw AssertionError(message)
    }

    private fun sha(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun word(data: ByteArray, row: Int, lane: Int, value: Int) {
        val i = row * ROW + 2 * lane
        data[i] = value.toByte()
        data[i + 1] = (value ushr 8).toByte()
    }

    private fun lane(lane: Int, hex: String) {
        for ((k, value) in hex.split(' ').withIndex()) word(raw, k, lane, value.toInt(16))
    }

    private fun damage(source: ByteArray): ByteArray {
        val bytes = source.clone()
        bytes[ROW] = -1
        bytes[ROW + 1] = -1
        bytes[ROW + 2] = 41
        bytes[59 * ROW - 1] = 0
        return bytes
    }

    private fun crc(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes, ROW, 58 * ROW)
        return crc.value
    }

    private fun run(input: ByteArray, record: ByteArray, target: Long, expected: ByteArray, code: Int) {
        val pcm = Files.write(root.resolve("input"), input)
        val reference = Files.write(root.resolve("raw"), record)
        val result = root.resolve("result")
        val builder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx32m", "-cp", System.getProperty("java.class.path"), "CtdbWorker"
        )
        builder.environment().keys.removeIf { !it.equals("SystemRoot", ignoreCase = true) }
        val child = builder.start()
        try {
            DataOutputStream(child.outputStream).use { out ->
                out.writeUTF(pcm.toString())
                out.writeUTF(reference.toString())
                out.writeUTF(result.toString())
                out.writeLong(SIZE.toLong())
                out.writeLong(target)
                out.writeUTF(sha(input))
                out.writeUTF(sha(record))
                out.writeUTF(sha(expected))
            }
            check(child.waitFor(15, TimeUnit.SECONDS), "timeout")
            check(child.exitValue() == code, "expected $code got ${child.exitValue()}")
            check(child.inputStream.read() == -1 && child.errorStream.read() == -1, "worker leaked diagnostics")
        } finally {
            child.destroyForcibly().waitFor()
        }
        if (code == 0) {
            check(expected.contentEquals(Files.readAllBytes(result)), "wrong output")
            Files.delete(result)
        }
        check(input.contentEquals(Files.readAllBytes(pcm)) && record.contentEquals(Files.readAllBytes(reference)), "mutation")
        Files.list(root).use { files -> check(files.count() == 2L, "leftover result or staging") }
    }

    private fun vectors() {
        word(original, 1, 0, 0x1234)
        word(original, 4, 0, 0x4567)
        word(original, 42, 1, 0x8001)
        word(original, 58, 11759, 0xabcd)
        word(original, 29, 5555, 0x0123)
        lane(0, "5753 11EB 1365 7491 A989 00AE 2E8C BEFB")
        lane(1, "8001 1DF4 B5E1 6227 AFB6 0154 09C0 0157")
        lane(5555, "0123 E9A2 5C18 3799 ED83 5BE2 759A 6C58")
        lane(11759, "ABCD ABCD ABCD ABCD ABCD ABCD ABCD ABCD")
        val bad = damage(original)
        check(
            sha(raw) == "ec879daf0ae3f71e55499aa34135ef6a3a919ea455f4e4714cb131190faa2090" && crc(bad) == 0x49bfc377L,
            "sparse oracle"
        )
        run(bad, raw, CRC, original, 0)
        val dense = ByteArray(SIZE) { (it % 251).toByte() }
        val matrix = ByteArray(8 * ROW)
        // Direct bit recurrence independent of production field tables.
        for (lane in 0 until 11760) {
            for (k in 0 until 8) {
                var v = 0
                for (row in 1..58) {
                    repeat(k) { v = (v shl 1) xor (if (v and 32768 == 0) 0 else 0x1100b) }
                    val p = row * ROW + lane * 2
                    val sample = (dense[p].toInt() and 255) or ((dense[p + 1].toInt() and 255) shl 8)
                    v = v xor sample
                }
                word(matrix, k, lane, v)
            }
        }
        check(
            sha(matrix) == "211f113fa7306bed47b7cc402016079dbfcf53cd0948fa2666c38ad621aef977" && crc(damage(dense)) == 0xea685515L,
            "dense oracle"
        )
        run(damage(dense), matrix, 0xe4271471L, dense, 0)
        val burst = ByteArray(SIZE)
        burst.fill(-1, 300 * 2352, 310 * 2352)
        check(crc(burst) == 0xba081c68L, "burst oracle")
        run(burst, ByteArray(raw.size), 0x4d7a5233L, ByteArray(SIZE), 0)
        run(bad, raw, CRC xor 1L, original, 43)
        run(bad, raw, CRC, bad, 43)
        run(bad, ByteArray(32), CRC, original, 43)
        run(bad.copyOf(SIZE - 1), raw, CRC, original, 42)
        val corrupt = raw.clone()
        corrupt[corrupt.lastIndex] = 1
        run(bad, corrupt, CRC, original, 43)
        val twice = bad.clone()
        word(twice, 2, 0, 0xffff)
        run(twice, raw, CRC, original, 43)
        run(original, raw, CRC, original, 44)
        bad[0] = 1
        run(bad, raw, CRC, original, 43)
    }

    private fun delivery() {
        val bad = damage(original)
        val record = Files.write(root.resolve("raw"), raw)
        val key = Store.Binding(Server.hash(ServerTest.A), "a".repeat(64), sha(bad))
        val trusted = mapOf(key to CtdbWorker.Reference(record, SIZE.toLong(), CRC, sha(raw), sha(original)))
        val manifest = ServerTest.manifest("local", sha(bad)).replace("\"size\":8,", "\"size\":$SIZE,")
        try {
            Server(root, 0, setOf(ServerTest.A, ServerTest.B), ServerTest.now::get, null, 1000, trusted).use { server ->
                ServerTest.base = "http://127.0.0.1:${server.port()}/v1/"
                val route = ServerTest.session(manifest)
                val download = "$route/result"
                ServerTest.call("GET", download, ServerTest.A, "", 404, "NOT_FOUND")
                for (start in 0 until SIZE step 1000000) {
                    val chunk = bad.copyOfRange(start, minOf(SIZE, start + 1000000))
                    val request = HttpRequest.newBuilder(URI.create(ServerTest.base + route))
                        .header("Authorization", "Bearer ${ServerTest.A}")
                        .header("Upload-Offset", start.toString())
                        .header("X-Chunk-SHA256", sha(chunk))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk)).build()
                    check(ServerTest.client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200, "upload")
                }
                ServerTest.await(route, "REPAIRED")
                server.cleanup()
                ServerTest.call("GET", download, ServerTest.B, "", 404, "NOT_FOUND")
                ServerTest.call("GET", download, "unknown", "", 401, "UNAUTHORIZED")
                val get = HttpRequest.newBuilder(URI.create(ServerTest.base + download))
                    .header("Authorization", "Bearer ${ServerTest.A}").build()
                val result = ServerTest.client.send(get, HttpResponse.BodyHandlers.ofByteArray())
                check(result.statusCode() == 200 && result.body().contentEquals(original), "private result")
                val id = route.substring(8)
                check(!Files.exists(root.resolve("$id.pcm")), "retained source")
                Files.write(root.resolve("$id.result"), bad)
                ServerTest.call("GET", download, ServerTest.A, "", 404, "NOT_FOUND")
                ServerTest.call("DELETE", route, ServerTest.A, "", 200, "CANCELLED")
                ServerTest.call("GET", download, ServerTest.A, "", 404, "NOT_FOUND")
                check(!Files.exists(root.resolve("$id.result")), "retained result")
            }
        } finally {
            ServerTest.client.close()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        root = Files.createTempDirectory(Path.of("server/build"), "repair-")
        try {
            vectors()
            delivery()
            println("PASS isolated sparse, dense, full-stride repair, integrity, rejection and cleanup")
        } finally {
            Files.walk(root).use { files ->
                for (path in files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path)
            }
        }
    }
}

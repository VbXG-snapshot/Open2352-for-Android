// SPDX-License-Identifier: Apache-2.0
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.HexFormat
import java.util.zip.CRC32
import kotlin.system.exitProcess

/**
 * Offline CUETools 2.2.6, offset zero, contiguous INDEX 01 stereo PCM only.
 * A trusted local caller binds the raw matrix, protected CTDB CRC and complete
 * corrected PCM SHA-256 (including excluded edges) to a single recording.
 * File names and pins arrive on a private pipe, never the command line.
 * The caller owns a private directory and must reap .part on forced termination.
 */
object CtdbWorker {
    const val DIGEST = 42
    const val REJECT = 43
    const val UNCHANGED = 44

    private const val LANES = 11760
    private const val ROW = 2 * LANES
    private const val ROOTS = 8
    private const val ORDER = 65535
    private val log = IntArray(ORDER + 1)
    private val exp = IntArray(ORDER + ROOTS)

    init {
        var x = 1
        for (i in exp.indices) {
            exp[i] = x
            if (i < ORDER) log[x] = i
            x = (x shl 1) xor (if (x < 32768) 0 else 0x1100b)
        }
    }

    @JvmRecord
    data class Reference(val raw: Path, val size: Long, val crc: Long, val rawSha: String, val resultSha: String)

    @JvmRecord
    data class Job(val input: Path, val output: Path, val inputSha: String, val reference: Reference) {
        @Throws(IOException::class)
        fun send(child: Process) {
            DataOutputStream(child.outputStream).use { pipe ->
                pipe.writeUTF(input.toString())
                pipe.writeUTF(reference.raw.toString())
                pipe.writeUTF(output.toString())
                pipe.writeLong(reference.size)
                pipe.writeLong(reference.crc)
                pipe.writeUTF(inputSha)
                pipe.writeUTF(reference.rawSha)
                pipe.writeUTF(reference.resultSha)
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val status = try {
            DataInputStream(System.`in`).use { pipe ->
                val input = Path.of(pipe.readUTF())
                val raw = Path.of(pipe.readUTF())
                val output = Path.of(pipe.readUTF())
                val size = pipe.readLong()
                val crc = pipe.readLong()
                val inputSha = pipe.readUTF()
                val ref = Reference(raw, size, crc, pipe.readUTF(), pipe.readUTF())
                if (pipe.read() == -1) repair(Job(input, output, inputSha, ref)) else REJECT
            }
        } catch (_: IOException) {
            REJECT
        } catch (_: RuntimeException) {
            REJECT
        }
        exitProcess(status)
    }

    private fun digest(): MessageDigest = try {
        MessageDigest.getInstance("SHA-256")
    } catch (e: NoSuchAlgorithmException) {
        throw AssertionError(e)
    }

    private fun matches(digest: MessageDigest, expected: String): Boolean =
        HexFormat.of().formatHex(digest.digest()) == expected

    private fun open(file: Path): DataInputStream {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IOException()
        return DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS))
    }

    private fun word(bytes: ByteArray, p: Int): Int =
        (bytes[p].toInt() and 255) or ((bytes[p + 1].toInt() and 255) shl 8)

    private fun accumulate(moments: IntArray, row: ByteArray) {
        for (k in 0 until ROOTS) {
            val base = k * LANES
            for (lane in 0 until LANES) {
                val v = moments[base + lane]
                moments[base + lane] = (if (v == 0) 0 else exp[log[v] + k]) xor word(row, 2 * lane)
            }
        }
    }

    // One altered symbol contributes E * (2^distance)^k. Require all eight witnesses.
    private fun locate(moments: IntArray, raw: ByteArray, rows: Int, positions: IntArray, masks: IntArray): Int {
        var count = 0
        for (lane in 0 until LANES) {
            val e = moments[lane] xor word(raw, 2 * lane)
            val first = moments[LANES + lane] xor word(raw, ROW + 2 * lane)
            if ((e == 0) != (first == 0)) return -1
            val distance = (log[first] - log[e] + ORDER) % ORDER
            if (distance >= rows) return -1
            for (k in 2 until ROOTS) {
                val i = k * LANES + lane
                val predicted = if (e == 0) 0 else exp[(log[e] + distance * k) % ORDER]
                if ((moments[i] xor word(raw, 2 * i)) != predicted) return -1
            }
            if (e != 0) {
                positions[lane] = rows - distance
                masks[lane] = e
                count++
            }
        }
        return count
    }

    private fun repair(job: Job): Int {
        val ref = job.reference
        if (ref.size < 3L * ROW || ref.size > 1_073_741_824L || ref.size % 2352 != 0L ||
            ref.crc !in 0L..0xffffffffL || Files.exists(job.output, NOFOLLOW_LINKS)
        ) return REJECT

        val size = ref.size.toInt()
        val rows = size / ROW - 2
        val raw = open(ref.raw).use { it.readNBytes(ROOTS * ROW + 1) }
        if (raw.size != ROOTS * ROW || HexFormat.of().formatHex(digest().digest(raw)) != ref.rawSha) return REJECT

        val moments = IntArray(ROOTS * LANES)
        val buffer = ByteArray(ROW)
        val source = digest()
        open(job.input).use { input ->
            for (pos in 0 until size step ROW) {
                val n = minOf(ROW, size - pos)
                if (input.readNBytes(buffer, 0, n) != n) return DIGEST
                source.update(buffer, 0, n)
                if (pos in ROW..rows * ROW) accumulate(moments, buffer)
            }
            if (input.read() != -1 || !matches(source, job.inputSha)) return DIGEST
        }

        val positions = IntArray(LANES)
        val masks = IntArray(LANES)
        val count = locate(moments, raw, rows, positions, masks)
        if (count < 0) return REJECT
        val part = staging(job.output)
        if (Files.getFileStore(part.toAbsolutePath().parent).supportsFileAttributeView("posix")) {
            Files.createFile(part, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            Files.createFile(part) // inherits private directory ACL on Windows
        }
        try {
            val crc = CRC32()
            val corrected = digest()
            open(job.input).use { input ->
                Files.newOutputStream(part, WRITE, NOFOLLOW_LINKS).use { output ->
                    for (pos in 0 until size step ROW) {
                        val n = minOf(ROW, size - pos)
                        input.readFully(buffer, 0, n)
                        source.update(buffer, 0, n)
                        if (pos in ROW..rows * ROW) {
                            for (i in 0 until LANES) {
                                if (positions[i] != pos / ROW) continue
                                val p = 2 * i
                                buffer[p] = (buffer[p].toInt() xor masks[i]).toByte()
                                buffer[p + 1] = (buffer[p + 1].toInt() xor (masks[i] ushr 8)).toByte()
                            }
                            crc.update(buffer)
                        }
                        corrected.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    if (input.read() != -1 || !matches(source, job.inputSha)) return DIGEST
                }
            }
            if (crc.value != ref.crc || !matches(corrected, ref.resultSha) || !verified(part, ref.size, ref.resultSha)) {
                return REJECT
            }
            if (count == 0) return UNCHANGED
            Files.move(part, job.output)
            return 0
        } finally {
            Files.deleteIfExists(part)
        }
    }

    @JvmStatic
    fun staging(output: Path): Path = output.resolveSibling("${output.fileName}.part")

    @JvmStatic
    @Throws(IOException::class)
    fun verified(file: Path, size: Long, sha: String): Boolean {
        val hash = digest()
        return open(file).use { input ->
            val buffer = ByteArray(ROW)
            var remaining = size
            while (remaining > 0) {
                val n = minOf(remaining, ROW.toLong()).toInt()
                input.readFully(buffer, 0, n)
                hash.update(buffer, 0, n)
                remaining -= n
            }
            input.read() == -1 && matches(hash, sha)
        }
    }
}

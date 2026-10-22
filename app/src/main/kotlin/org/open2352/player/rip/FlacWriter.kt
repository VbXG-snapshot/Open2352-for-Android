package org.open2352.player.rip

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
/** CDDA FLAC writer: variable-block frames, fixed predictors and partitioned Rice residuals. */
open class FlacWriter @Throws(IOException::class) constructor(
    private val file: File,
    private val title: String?,
    private val artist: String?,
    private val album: String?,
    private val trackNumber: Int
) : Closeable {
    private val raf: RandomAccessFile
    private var year: String? = null
    private var genre: String? = null
    private var comment: String? = null
    private var coverJpeg: ByteArray? = null
    private var coverWidth = 0
    private var coverHeight = 0
    private var compressLevel = DEFAULT_LEVEL
    private var expectedTotalSamples = -1L
    private var pending = ByteArray(BLOCK_BYTES + 64 * 1024)
    private var pendingLen = 0
    private val md5 = Md5()
    private var totalSamples = 0L
    private var minBlock = Int.MAX_VALUE
    private var maxBlock = 0
    private var prevBlock = -1
    private var minFrameSize = Int.MAX_VALUE
    private var maxFrameSize = 0
    private var vorbisWritten = false
    private var closed = false

    init {
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        writeStreamHeader()
    }

    open fun setCover(jpeg: ByteArray?, width: Int, height: Int) {
        if (vorbisWritten) throw IllegalStateException("Metadata already written")
        coverJpeg = if (jpeg != null && jpeg.isNotEmpty()) jpeg else null
        coverWidth = width
        coverHeight = height
    }

    open fun setExtra(year: String?, genre: String?, comment: String?) {
        this.year = year
        this.genre = genre
        this.comment = comment
    }

    open fun setCompressLevel(level: Int) {
        compressLevel = if (level < 0) -1 else if (level > 8) 8 else level
    }

    open fun setTotalSamples(totalSamples: Long) {
        expectedTotalSamples = totalSamples
    }

    @Throws(IOException::class)
    open fun write(data: ByteArray) {
        write(data, 0, data.size)
    }

    @Throws(IOException::class)
    open fun write(data: ByteArray?, off: Int, len: Int) {
        if (closed) throw IOException("FlacWriter 已关闭")
        if (pendingLen + len > pending.size) {
            val bigger = ByteArray(Math.max(pending.size * 2, pendingLen + len))
            System.arraycopy(pending, 0, bigger, 0, pendingLen)
            pending = bigger
        }
        System.arraycopy(data, off, pending, pendingLen, len)
        pendingLen += len
        while (pendingLen >= BLOCK_BYTES) encodeFrame(BLOCK_SIZE)
    }

    @Throws(IOException::class)
    override fun close() {
        if (closed) return
        closed = true
        var error: IOException? = null
        try {
            val remainSamples = pendingLen / (CHANNELS * (BITS_PER_SAMPLE / 8))
            if (remainSamples > 0) encodeFrame(remainSamples) else ensureVorbisComment()
            backfillStreamInfo()
        } catch (e: IOException) {
            error = e
        }
        try {
            raf.close()
        } catch (e: IOException) {
            if (error == null) error = e
        }
        if (error != null) throw error
    }

    open fun abort() {
        closed = true
        try {
            raf.close()
        } catch (ignored: IOException) {
        }
        if (file.exists() && !file.delete()) {
            System.err.println("FlacWriter: 半成品文件删除失败: " + file.absolutePath)
        }
    }

    // Kotlin has no package-private visibility; retain the unmangled JVM helper name.
    open fun expectedTotalSamples(): Long = expectedTotalSamples

    @Throws(IOException::class)
    private fun writeStreamHeader() {
        raf.writeBytes("fLaC")
        raf.write(0x00)
        raf.write(byteArrayOf(0, 0, 34))
        raf.write(ByteArray(34))
    }

    @Throws(IOException::class)
    private fun ensureVorbisComment() {
        if (!vorbisWritten) {
            vorbisWritten = true
            writeVorbisComment()
        }
    }

    @Throws(IOException::class)
    private fun writeVorbisComment() {
        val body = ByteArrayOutputStream()
        val vendor = VENDOR.toByteArray(UTF_8)
        writeLeInt(body, vendor.size)
        body.write(vendor)
        val entries = ByteArrayOutputStream()
        var count = 0
        count += writeVorbisEntry(entries, "TITLE", title)
        count += writeVorbisEntry(entries, "ARTIST", artist)
        count += writeVorbisEntry(entries, "ALBUM", album)
        count += writeVorbisEntry(entries, "TRACKNUMBER", if (trackNumber > 0) trackNumber.toString() else null)
        count += writeVorbisEntry(entries, "DATE", year)
        count += writeVorbisEntry(entries, "GENRE", genre)
        count += writeVorbisEntry(entries, "COMMENT", comment)
        writeLeInt(body, count)
        entries.writeTo(body)
        val b = body.toByteArray()
        raf.write(if (coverJpeg == null) 0x84 else 0x04)
        raf.write(byteArrayOf((b.size shr 16).toByte(), (b.size shr 8).toByte(), b.size.toByte()))
        raf.write(b)
        val cover = coverJpeg
        if (cover != null) {
            val size = 42 + cover.size
            if (size > 0xffffff) throw IOException("Cover exceeds FLAC metadata block limit")
            raf.write(0x86)
            raf.write(byteArrayOf((size shr 16).toByte(), (size shr 8).toByte(), size.toByte()))
            raf.writeInt(3)
            raf.writeInt(10)
            raf.writeBytes("image/jpeg")
            raf.writeInt(0)
            raf.writeInt(coverWidth)
            raf.writeInt(coverHeight)
            raf.writeInt(24)
            raf.writeInt(0)
            raf.writeInt(cover.size)
            raf.write(cover)
        }
    }

    @Throws(IOException::class)
    private fun backfillStreamInfo() {
        val minB: Int
        val maxB: Int
        if (maxBlock == 0) {
            minB = BLOCK_SIZE
            maxB = BLOCK_SIZE
        } else {
            minB = if (minBlock == Int.MAX_VALUE) prevBlock else minBlock
            maxB = maxBlock
        }
        val minF = if (minFrameSize == Int.MAX_VALUE) 0 else minFrameSize
        val b = ByteArray(34)
        put16(b, 0, minB)
        put16(b, 2, maxB)
        put24(b, 4, minF)
        put24(b, 7, maxFrameSize)
        val packed = (SAMPLE_RATE.toLong() shl 44) or ((CHANNELS - 1).toLong() shl 41) or
            ((BITS_PER_SAMPLE - 1).toLong() shl 36) or (totalSamples and 0xfffffffffL)
        for (i in 0 until 8) b[10 + i] = (packed shr (56 - 8 * i)).toByte()
        val digest = md5.digest()
        System.arraycopy(digest, 0, b, 18, 16)
        val end = raf.filePointer
        raf.seek(STREAMINFO_BODY_OFFSET)
        raf.write(b)
        raf.seek(end)
    }

    @Throws(IOException::class)
    private fun encodeFrame(n: Int) {
        ensureVorbisComment()
        val bytes = n * CHANNELS * (BITS_PER_SAMPLE / 8)
        md5.update(pending, 0, bytes)
        val left = IntArray(n)
        val right = IntArray(n)
        var p = 0
        for (i in 0 until n) {
            left[i] = ((pending[p++].toInt() and 0xff) or (pending[p++].toInt() shl 8)).toShort().toInt()
            right[i] = ((pending[p++].toInt() and 0xff) or (pending[p++].toInt() shl 8)).toShort().toInt()
        }
        val bw = BitWriter(bytes / 2 + 64)
        val header = buildFrameHeader(totalSamples, n)
        bw.writeBytes(header)
        encodeSubframe(bw, left, n)
        encodeSubframe(bw, right, n)
        bw.alignToByte()
        val body = bw.toByteArray()
        val crc = crc16(body, 0, body.size)
        raf.write(body)
        raf.write(crc shr 8)
        raf.write(crc and 0xff)
        val frameSize = body.size + 2
        if (frameSize < minFrameSize) minFrameSize = frameSize
        if (frameSize > maxFrameSize) maxFrameSize = frameSize
        if (prevBlock >= 0) {
            if (prevBlock < minBlock) minBlock = prevBlock
        }
        if (n > maxBlock) maxBlock = n
        prevBlock = n
        totalSamples += n
        pendingLen -= bytes
        System.arraycopy(pending, bytes, pending, 0, pendingLen)
    }

    private fun encodeSubframe(bw: BitWriter, samples: IntArray, n: Int) {
        if (compressLevel < 0) {
            bw.writeBits((1 shl 1).toLong(), 8)
            for (i in 0 until n) bw.writeBits((samples[i] and 0xffff).toLong(), BITS_PER_SAMPLE)
            return
        }
        val orders = LEVEL_ORDERS[compressLevel]
        var bestOrder = -1
        var bestResidual: IntArray? = null
        var bestCost = Long.MAX_VALUE
        for (i in orders.indices) {
            val order = orders[i]
            if (order > n) continue
            val p = adjustPartOrder(LEVEL_PART_ORDER[compressLevel], n, order)
            val residual = computeResidual(samples, n, order)
            val cost = estimateCost(residual, order, n, p)
            if (cost < bestCost) {
                bestCost = cost
                bestOrder = order
                bestResidual = residual
            }
        }
        if (bestOrder < 0) {
            bestOrder = 0
            bestResidual = computeResidual(samples, n, 0)
        }
        val partOrder = adjustPartOrder(LEVEL_PART_ORDER[compressLevel], n, bestOrder)
        bw.writeBits(((8 or bestOrder) shl 1).toLong(), 8)
        for (i in 0 until bestOrder) bw.writeBits((samples[i] and 0xffff).toLong(), BITS_PER_SAMPLE)
        writeResidual(bw, bestResidual!!, bestOrder, n, partOrder)
    }

    private fun estimateCost(residual: IntArray, order: Int, n: Int, partOrder: Int): Long {
        var cost = 0L
        val partSamples = n shr partOrder
        var off = 0
        var count = partSamples - order
        val parts = 1 shl partOrder
        for (p in 0 until parts) {
            cost += bestPartitionCost(residual, off, count)
            off += count
            count = partSamples
        }
        return cost
    }

    private fun bestPartitionCost(residual: IntArray, off: Int, count: Int): Long {
        if (count <= 0) return 4
        val est = estimateRiceK(residual, off, count)
        val from = clampK(est + LEVEL_RICE_LO[compressLevel])
        val to = clampK(est + LEVEL_RICE_HI[compressLevel])
        var best = Long.MAX_VALUE
        for (k in from..to) {
            val c = riceCost(residual, off, count, k)
            if (c < best) best = c
        }
        return best
    }

    private fun pickRiceK(residual: IntArray, off: Int, count: Int): Int {
        if (count <= 0) return 0
        val est = estimateRiceK(residual, off, count)
        val from = clampK(est + LEVEL_RICE_LO[compressLevel])
        val to = clampK(est + LEVEL_RICE_HI[compressLevel])
        var bestK = from
        var best = Long.MAX_VALUE
        for (k in from..to) {
            val c = riceCost(residual, off, count, k)
            if (c < best) {
                best = c
                bestK = k
            }
        }
        return bestK
    }

    private fun writeResidual(bw: BitWriter, residual: IntArray, order: Int, n: Int, partOrder: Int) {
        bw.writeBits(0, 2)
        bw.writeBits(partOrder.toLong(), 4)
        val partSamples = n shr partOrder
        var off = 0
        var count = partSamples - order
        val parts = 1 shl partOrder
        for (p in 0 until parts) {
            val k = pickRiceK(residual, off, count)
            bw.writeBits(k.toLong(), 4)
            for (i in off until off + count) {
                val u = zigzag(residual[i])
                bw.writeUnary((u shr k).toInt())
                if (k > 0) bw.writeBits(u and ((1L shl k) - 1), k)
            }
            off += count
            count = partSamples
        }
    }

    private class BitWriter(capacity: Int) {
        private val out = ByteArrayOutputStream(capacity)
        private var acc = 0
        private var accBits = 0

        fun writeBits(value: Long, bits: Int) {
            if (accBits == 0 && bits == 8) {
                out.write(value.toInt() and 0xff)
                return
            }
            if (accBits == 0 && bits == 16) {
                out.write((value shr 8).toInt() and 0xff)
                out.write(value.toInt() and 0xff)
                return
            }
            for (i in bits - 1 downTo 0) {
                acc = (acc shl 1) or ((value shr i) and 1).toInt()
                accBits++
                if (accBits == 8) {
                    out.write(acc)
                    acc = 0
                    accBits = 0
                }
            }
        }

        fun writeUnary(zeros: Int) {
            var remaining = zeros
            while (accBits == 0 && remaining >= 8) {
                out.write(0)
                remaining -= 8
            }
            for (i in 0 until remaining) writeBits(0, 1)
            writeBits(1, 1)
        }

        fun writeBytes(b: ByteArray) {
            if (accBits != 0) throw IllegalStateException("帧头写入时未字节对齐")
            out.write(b, 0, b.size)
        }

        fun alignToByte() {
            if (accBits > 0) {
                out.write(acc shl (8 - accBits))
                acc = 0
                accBits = 0
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /** RFC 1321; all round arithmetic remains overflowing JVM Int arithmetic. */
    class Md5 {
        private val state = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476)
        private val buf = ByteArray(64)
        private var bufLen = 0
        private var totalLen = 0L
        private var digested = false

        fun update(data: ByteArray?, off: Int, len: Int) {
            totalLen += len
            var p = off
            var remaining = len
            if (bufLen > 0) {
                val take = Math.min(64 - bufLen, remaining)
                System.arraycopy(data, p, buf, bufLen, take)
                bufLen += take
                p += take
                remaining -= take
                if (bufLen == 64) {
                    compress(buf, 0)
                    bufLen = 0
                }
            }
            while (remaining >= 64) {
                compress(data!!, p)
                p += 64
                remaining -= 64
            }
            if (remaining > 0) {
                System.arraycopy(data, p, buf, 0, remaining)
                bufLen = remaining
            }
        }

        fun digest(): ByteArray {
            if (!digested) {
                digested = true
                val bitLen = totalLen * 8
                update(byteArrayOf(0x80.toByte()), 0, 1)
                while (bufLen != 56) update(byteArrayOf(0), 0, 1)
                val lenBytes = ByteArray(8)
                for (i in 0 until 8) lenBytes[i] = (bitLen shr (8 * i)).toByte()
                updateRaw(lenBytes, 0, 8)
            }
            val out = ByteArray(16)
            for (i in 0 until 4) {
                out[i * 4] = state[i].toByte()
                out[i * 4 + 1] = (state[i] shr 8).toByte()
                out[i * 4 + 2] = (state[i] shr 16).toByte()
                out[i * 4 + 3] = (state[i] shr 24).toByte()
            }
            return out
        }

        private fun updateRaw(data: ByteArray, off: Int, len: Int) {
            System.arraycopy(data, off, buf, bufLen, len)
            bufLen += len
            if (bufLen == 64) {
                compress(buf, 0)
                bufLen = 0
            }
        }

        private fun compress(block: ByteArray, off: Int) {
            val m = IntArray(16)
            for (i in 0 until 16) {
                m[i] = (block[off + i * 4].toInt() and 0xff) or
                    ((block[off + i * 4 + 1].toInt() and 0xff) shl 8) or
                    ((block[off + i * 4 + 2].toInt() and 0xff) shl 16) or
                    ((block[off + i * 4 + 3].toInt() and 0xff) shl 24)
            }
            var a = state[0]
            var b = state[1]
            var c = state[2]
            var d = state[3]
            for (i in 0 until 64) {
                val f: Int
                val g: Int
                val round = i shr 4
                if (round == 0) {
                    f = (b and c) or (b.inv() and d)
                    g = i
                } else if (round == 1) {
                    f = (d and b) or (d.inv() and c)
                    g = (5 * i + 1) and 15
                } else if (round == 2) {
                    f = b xor c xor d
                    g = (3 * i + 5) and 15
                } else {
                    f = c xor (b or d.inv())
                    g = (7 * i) and 15
                }
                val tmp = d
                d = c
                c = b
                b += Integer.rotateLeft(a + f + K[i] + m[g], S[i])
                a = tmp
            }
            state[0] += a
            state[1] += b
            state[2] += c
            state[3] += d
        }

        private companion object {
            val K = intArrayOf(
                0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db, 0xc1bdceee.toInt(),
                0xf57c0faf.toInt(), 0x4787c62a, 0xa8304613.toInt(), 0xfd469501.toInt(),
                0x698098d8, 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(),
                0x6b901122, 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821,
                0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51, 0xe9b6c7aa.toInt(),
                0xd62f105d.toInt(), 0x02441453, 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
                0x21e1cde6, 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed,
                0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9, 0x8d2a4c8a.toInt(),
                0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122, 0xfde5380c.toInt(),
                0xa4beea44.toInt(), 0x4bdecfa9, 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
                0x289b7ec6, 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05,
                0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8, 0xc4ac5665.toInt(),
                0xf4292244.toInt(), 0x432aff97, 0xab9423a7.toInt(), 0xfc93a039.toInt(),
                0x655b59c3, 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
                0x6fa87e4f, 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1,
                0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb, 0xeb86d391.toInt()
            )
            val S = intArrayOf(
                7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
                5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
                4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
                6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
            )
        }
    }

    private companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 2
        private const val BITS_PER_SAMPLE = 16
        private const val BLOCK_SIZE = 4096
        private const val BLOCK_BYTES = BLOCK_SIZE * CHANNELS * (BITS_PER_SAMPLE / 8)
        private const val STREAMINFO_BODY_OFFSET = 8L
        private val UTF_8 = Charsets.UTF_8
        private const val VENDOR = "Open2352"
        private const val DEFAULT_LEVEL = 5
        private val LEVEL_ORDERS = arrayOf(intArrayOf(0), intArrayOf(0, 1), intArrayOf(0, 1, 2),
            intArrayOf(1, 2, 3), intArrayOf(1, 2, 3), intArrayOf(2, 3, 4),
            intArrayOf(2, 3, 4), intArrayOf(1, 2, 3, 4), intArrayOf(0, 1, 2, 3, 4))
        private val LEVEL_PART_ORDER = intArrayOf(0, 0, 2, 3, 4, 4, 5, 5, 6)
        private val LEVEL_RICE_LO = intArrayOf(0, 0, 0, 0, 0, -1, -2, -2, -2)
        private val LEVEL_RICE_HI = intArrayOf(0, 0, 1, 1, 1, 1, 2, 2, 2)

        @JvmStatic
        @Throws(IOException::class)
        private fun writeVorbisEntry(out: ByteArrayOutputStream, key: String, value: String?): Int {
            if (value == null || value.isEmpty()) return 0
            val v = (key + "=" + value).toByteArray(UTF_8)
            writeLeInt(out, v.size)
            out.write(v)
            return 1
        }

        @JvmStatic
        private fun buildFrameHeader(sampleNumber: Long, blocksize: Int): ByteArray {
            val h = ByteArrayOutputStream(16)
            h.write(0xff)
            h.write(0xf9)
            h.write(0x70 or 0x09)
            h.write(0x10 or 0x08)
            writeCodedNumber(h, sampleNumber)
            val bs = blocksize - 1
            h.write(bs shr 8)
            h.write(bs and 0xff)
            val head = h.toByteArray()
            h.write(crc8(head, 0, head.size))
            return h.toByteArray()
        }

        @JvmStatic
        private fun writeCodedNumber(out: ByteArrayOutputStream, v: Long) {
            if (v < 0x80) {
                out.write(v.toInt())
            } else if (v < 0x800) {
                out.write(0xc0 or (v shr 6).toInt())
                out.write(0x80 or (v and 0x3f).toInt())
            } else if (v < 0x10000) {
                out.write(0xe0 or (v shr 12).toInt())
                writeContBytes(out, v, 2)
            } else if (v < 0x200000) {
                out.write(0xf0 or (v shr 18).toInt())
                writeContBytes(out, v, 3)
            } else if (v < 0x4000000) {
                out.write(0xf8 or (v shr 24).toInt())
                writeContBytes(out, v, 4)
            } else if (v < 0x80000000L) {
                out.write(0xfc or (v shr 30).toInt())
                writeContBytes(out, v, 5)
            } else {
                out.write(0xfe)
                writeContBytes(out, v, 6)
            }
        }

        @JvmStatic
        private fun writeContBytes(out: ByteArrayOutputStream, v: Long, count: Int) {
            for (i in count - 1 downTo 0) out.write(0x80 or ((v shr (6 * i)) and 0x3f).toInt())
        }

        @JvmStatic
        private fun computeResidual(x: IntArray, n: Int, order: Int): IntArray {
            val r = IntArray(n - order)
            when (order) {
                0 -> for (i in 0 until n) r[i] = x[i]
                1 -> for (i in 1 until n) r[i - 1] = x[i] - x[i - 1]
                2 -> for (i in 2 until n) r[i - 2] = x[i] - 2 * x[i - 1] + x[i - 2]
                3 -> for (i in 3 until n) r[i - 3] = x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
                else -> for (i in 4 until n) r[i - 4] = x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
            }
            return r
        }

        @JvmStatic
        private fun adjustPartOrder(p: Int, blocksize: Int, order: Int): Int {
            var result = p
            while (result > 0 && blocksize % (1 shl result) != 0) result--
            while (result > 0 && (blocksize shr result) <= order) result--
            return result
        }

        @JvmStatic
        private fun estimateRiceK(residual: IntArray, off: Int, count: Int): Int {
            var sum = 0L
            for (i in off until off + count) sum += zigzag(residual[i])
            val mean = Math.max(1L, sum / count)
            var k = 0
            while (k < 14 && (mean shr (k + 1)) != 0L) k++
            return k
        }

        @JvmStatic
        private fun clampK(k: Int): Int = if (k < 0) 0 else if (k > 14) 14 else k

        @JvmStatic
        private fun riceCost(residual: IntArray, off: Int, count: Int, k: Int): Long {
            var cost = count.toLong() * (k + 1)
            for (i in off until off + count) cost += zigzag(residual[i]) shr k
            return cost
        }

        @JvmStatic
        private fun zigzag(r: Int): Long = if (r < 0) -r.toLong() * 2 - 1 else r.toLong() * 2

        @JvmStatic
        fun crc8(data: ByteArray?, off: Int, len: Int): Int {
            var crc = 0
            for (i in off until off + len) {
                crc = crc xor (data!![i].toInt() and 0xff)
                for (b in 0 until 8) {
                    crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) and 0xff else (crc shl 1) and 0xff
                }
            }
            return crc
        }

        @JvmStatic
        fun crc16(data: ByteArray?, off: Int, len: Int): Int {
            var crc = 0
            for (i in off until off + len) {
                crc = crc xor ((data!![i].toInt() and 0xff) shl 8)
                for (b in 0 until 8) {
                    crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x8005) and 0xffff else (crc shl 1) and 0xffff
                }
            }
            return crc
        }

        @JvmStatic
        private fun put16(b: ByteArray, off: Int, v: Int) {
            b[off] = (v shr 8).toByte()
            b[off + 1] = v.toByte()
        }

        @JvmStatic
        private fun put24(b: ByteArray, off: Int, v: Int) {
            b[off] = (v shr 16).toByte()
            b[off + 1] = (v shr 8).toByte()
            b[off + 2] = v.toByte()
        }

        @JvmStatic
        private fun writeLeInt(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
            out.write((v shr 16) and 0xff)
            out.write((v shr 24) and 0xff)
        }
    }
}

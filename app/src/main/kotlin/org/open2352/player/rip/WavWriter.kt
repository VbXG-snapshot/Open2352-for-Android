package org.open2352.player.rip

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
/** RIFF PCM writer with Latin-1 LIST INFO and optional JPEG APIC cover. */
open class WavWriter @Throws(IOException::class) constructor(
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
    private var dataBytes = 0L
    private var closed = false

    init {
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        writeHeader()
    }

    open fun setCover(jpeg: ByteArray?, width: Int, height: Int) {
        coverJpeg = if (jpeg != null && jpeg.isNotEmpty()) jpeg else null
    }

    open fun setExtra(year: String?, genre: String?, comment: String?) {
        this.year = year
        this.genre = genre
        this.comment = comment
    }

    @Throws(IOException::class)
    open fun write(data: ByteArray) {
        write(data, 0, data.size)
    }

    @Throws(IOException::class)
    open fun write(data: ByteArray, off: Int, len: Int) {
        raf.write(data, off, len)
        dataBytes += len
    }

    @Throws(IOException::class)
    override fun close() {
        if (closed) return
        closed = true
        var error: IOException? = null
        try {
            if (dataBytes % 2 != 0L) raf.write(0)
            writeInfoChunk()
            writeCoverChunk()
            val riffSize = raf.length() - 8
            raf.seek(4)
            writeLeInt(riffSize.toInt())
            raf.seek(40)
            writeLeInt(dataBytes.toInt())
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
            Log.w(TAG, "半成品文件删除失败: " + file.absolutePath)
        }
    }

    @Throws(IOException::class)
    private fun writeCoverChunk() {
        val cover = coverJpeg ?: return
        val frameSize = 14 + cover.size
        val tagSize = 10 + frameSize
        val chunkSize = 10 + tagSize
        raf.writeBytes("id3 ")
        writeLeInt(chunkSize)
        raf.writeBytes("ID3")
        raf.write(byteArrayOf(3, 0, 0))
        raf.write(byteArrayOf(((tagSize shr 21) and 127).toByte(),
            ((tagSize shr 14) and 127).toByte(), ((tagSize shr 7) and 127).toByte(),
            (tagSize and 127).toByte()))
        raf.writeBytes("APIC")
        raf.writeInt(frameSize)
        raf.writeShort(0)
        raf.write(0)
        raf.writeBytes("image/jpeg")
        raf.write(byteArrayOf(0, 3, 0))
        raf.write(cover)
        if ((chunkSize and 1) != 0) raf.write(0)
    }

    @Throws(IOException::class)
    private fun writeHeader() {
        raf.writeBytes("RIFF")
        writeLeInt(0)
        raf.writeBytes("WAVE")
        raf.writeBytes("fmt ")
        writeLeInt(16)
        writeLeShort(1)
        writeLeShort(CHANNELS)
        writeLeInt(SAMPLE_RATE)
        writeLeInt(SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8)
        writeLeShort(CHANNELS * BITS_PER_SAMPLE / 8)
        writeLeShort(BITS_PER_SAMPLE)
        raf.writeBytes("data")
        writeLeInt(0)
    }

    @Throws(IOException::class)
    private fun writeInfoChunk() {
        val payload = ByteArrayOutputStream()
        payload.write(byteArrayOf(73, 78, 70, 79), 0, 4)
        writeInfoEntry(payload, "INAM", title)
        writeInfoEntry(payload, "IART", artist)
        writeInfoEntry(payload, "IPRD", album)
        writeInfoEntry(payload, "ITRK", if (trackNumber > 0) trackNumber.toString() else null)
        writeInfoEntry(payload, "ICRD", year)
        writeInfoEntry(payload, "IGNR", genre)
        writeInfoEntry(payload, "ICMT", comment)
        val body = payload.toByteArray()
        if (body.size <= 4) return
        raf.writeBytes("LIST")
        writeLeInt(body.size)
        raf.write(body)
        if (body.size % 2 != 0) raf.write(0)
    }

    @Throws(IOException::class)
    private fun writeLeInt(v: Int) {
        raf.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
    }

    @Throws(IOException::class)
    private fun writeLeShort(v: Int) {
        raf.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
    }

    private companion object {
        private const val TAG = "Open2352.WavWriter"
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 2
        private const val BITS_PER_SAMPLE = 16
        val INFO_CHARSET = Charsets.ISO_8859_1
        val ASCII = Charsets.US_ASCII

        @JvmStatic
        @Throws(IOException::class)
        private fun writeInfoEntry(out: ByteArrayOutputStream, tag: String, value: String?) {
            if (value == null || value.isEmpty()) return
            val v = value.toByteArray(INFO_CHARSET)
            out.write(tag.toByteArray(ASCII))
            val size = v.size + 1
            out.write(byteArrayOf(size.toByte(), (size shr 8).toByte(), (size shr 16).toByte(), (size shr 24).toByte()))
            out.write(v)
            out.write(0)
            if (size % 2 != 0) out.write(0)
        }
    }
}

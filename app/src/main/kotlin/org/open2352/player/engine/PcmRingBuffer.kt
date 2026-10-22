package org.open2352.player.engine

/**
 * 线程安全的字节环形缓冲：读盘线程写入、播声线程读出。
 * 支持 abort：seek / stop / release 时可打断阻塞中的读写方，事后用 [reset] 恢复。
 */
open class PcmRingBuffer(capacity: Int) {
    private val buf: ByteArray
    private var head = 0 // 读位置
    private var tail = 0 // 写位置
    private var size = 0 // 当前数据量
    private var aborted = false
    private var generation = 0L

    @Synchronized fun epoch(): Long = generation

    /** All-or-nothing, nonblocking publication; never resurrect PCM cleared by seek. */
    @Synchronized fun writeIfCurrent(data: ByteArray, epoch: Long): Boolean {
        if (aborted || epoch != generation || data.size > buf.size - size) return false
        val first = minOf(data.size, buf.size - tail)
        data.copyInto(buf, tail, 0, first)
        data.copyInto(buf, 0, first, data.size)
        tail = (tail + data.size) % buf.size
        size += data.size
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (this as java.lang.Object).notifyAll()
        return true
    }

    /** Nonblocking dequeue using the generation captured before touching PCM. */
    @Synchronized fun readIfCurrent(dst: ByteArray, epoch: Long): Int {
        if (aborted || epoch != generation) return -1
        if (size == 0) return 0
        return read(dst, 0, dst.size)
    }

    init {
        if (capacity <= 0) throw IllegalArgumentException("capacity <= 0")
        buf = ByteArray(capacity)
    }

    @Synchronized
    open fun capacity(): Int = buf.size

    /** 当前可读字节数。 */
    @Synchronized
    open fun available(): Int = size

    /** 当前剩余可写字节数。 */
    @Synchronized
    open fun freeSpace(): Int = buf.size - size

    /** 写入全部数据；缓冲满时阻塞等待。 */
    @Throws(InterruptedException::class)
    open fun write(data: ByteArray?, off: Int, len: Int) {
        var written = 0
        synchronized(this) {
            while (written < len) {
                if (aborted) throw InterruptedException("ring aborted")
                if (size == buf.size) {
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (this as java.lang.Object).wait()
                    continue
                }
                val n = minOf(len - written, buf.size - size)
                val first = minOf(n, buf.size - tail)
                System.arraycopy(data, off + written, buf, tail, first)
                System.arraycopy(data, off + written + first, buf, 0, n - first)
                tail = (tail + n) % buf.size
                size += n
                written += n
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (this as java.lang.Object).notifyAll()
            }
        }
    }

    /** 读取最多 len 字节；无数据时阻塞等待。abort 后已无数据可读时返回 -1。 */
    @Throws(InterruptedException::class)
    open fun read(dst: ByteArray?, off: Int, len: Int): Int {
        synchronized(this) {
            while (size == 0) {
                if (aborted) return -1
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (this as java.lang.Object).wait()
            }
            val n = minOf(len, size)
            val first = minOf(n, buf.size - head)
            System.arraycopy(buf, head, dst, off, first)
            System.arraycopy(buf, 0, dst, off + first, n - first)
            head = (head + n) % buf.size
            size -= n
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (this as java.lang.Object).notifyAll()
            return n
        }
    }

    /** 清空全部数据并打断阻塞中的读写方（之后必须 [reset] 才能继续使用）。 */
    @Synchronized
    open fun abortAndClear() {
        aborted = true
        generation++
        head = 0
        tail = 0
        size = 0
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (this as java.lang.Object).notifyAll()
    }

    /** abort 之后恢复正常读写。 */
    @Synchronized
    open fun reset() {
        aborted = false
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (this as java.lang.Object).notifyAll()
    }
}

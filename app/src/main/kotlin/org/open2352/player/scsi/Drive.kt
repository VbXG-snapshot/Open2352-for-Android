package org.open2352.player.scsi

import android.util.Log
/** MMC drive command composition. Thread safety is the caller's responsibility. */
open class Drive @JvmOverloads constructor(
    private val transport: ScsiTransport?,
    private val nanoTime: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    data class SessionMetadata(val firmware: String?, val usbVendorId: Int?, val usbProductId: Int?,
        val connectionId: Int?, val firmwareKey: Long, val bridgeKey: Long)
    private var firmware: String? = null
    private var usbVendorId: Int? = null
    private var usbProductId: Int? = null
    private var connectionId: Int? = null
    /** Installed by the connection worker; never obtains serial numbers or performs I/O. */
    fun captureUsbMetadata(vendorId: Int, productId: Int, deviceId: Int) {
        usbVendorId = vendorId; usbProductId = productId; connectionId = deviceId
    }
    fun sessionMetadata(): SessionMetadata = SessionMetadata(firmware, usbVendorId, usbProductId, connectionId,
        firmware?.takeIf { it.isNotBlank() }?.let { it.fold(1L) { hash, ch -> (hash * 31 + ch.code) and Long.MAX_VALUE } } ?: 0,
        if (usbVendorId != null && usbProductId != null) ((usbVendorId!!.toLong() shl 16) or usbProductId!!.toLong()) + 1 else 0)

    @Throws(ScsiException::class)
    open fun inquiry(): String {
        val data = execWithRetry("INQUIRY", byteArrayOf(0x12, 0, 0, 0, 96, 0), null, 96, TIMEOUT_CMD_MS)
        if (data == null || data.size < 36) throw ScsiException("INQUIRY 响应过短")
        // Trim only code points <= U+0020, not all Kotlin whitespace.
        val vendor = String(data, 8, 8, Charsets.US_ASCII).trim { it <= ' ' }
        val product = String(data, 16, 16, Charsets.US_ASCII).trim { it <= ' ' }
        firmware = String(data, 32, 4, Charsets.US_ASCII).trim { it <= ' ' }
        return (vendor + " " + product).trim { it <= ' ' }
    }

    @Throws(ScsiException::class)
    open fun spinUp() {
        execWithRetry("START STOP UNIT", byteArrayOf(0x1B, 0, 0, 0, 1, 0), null, 0, TIMEOUT_CMD_MS)
    }

    @Throws(ScsiException::class)
    open fun eject() {
        val cdb = byteArrayOf(0x1B, 0, 0, 0, 2, 0)
        val deadline = nanoTime() + TIMEOUT_CMD_MS * 1_000_000L
        try {
            execWithRetry("START STOP UNIT(eject)", cdb, null, 0, TIMEOUT_CMD_MS, deadline)
        } catch (e: ScsiException) {
            if (e.invalidatesMediaSession() || e.fault == ScsiFault.CANCELLED || nanoTime() >= deadline) throw e
            try {
                checkCancelled(e.cause as? ScsiException ?: e)
                execWithRetry("PREVENT/ALLOW MEDIUM REMOVAL", byteArrayOf(0x1E, 0, 0, 0, 0, 0),
                    null, 0, TIMEOUT_CMD_MS, deadline)
                checkCancelled(e.cause as? ScsiException ?: e)
                if (nanoTime() >= deadline) throw e
                execWithRetry("START STOP UNIT(eject)", cdb, null, 0, TIMEOUT_CMD_MS, deadline)
            } catch (later: ScsiException) {
                retainTrigger(later, e.cause as? ScsiException ?: e)
                throw later
            }
        }
    }

    @Throws(ScsiException::class)
    open fun preventMediaRemoval(prevent: Boolean) {
        val cdb = byteArrayOf(0x1E, 0, 0, 0, (if (prevent) 1 else 0).toByte(), 0)
        execWithRetry("PREVENT/ALLOW MEDIUM REMOVAL", cdb, null, 0, TIMEOUT_CMD_MS)
    }

    @Throws(ScsiException::class)
    open fun waitReady(timeoutSec: Int) {
        val tur = ByteArray(6)
        val deadline = nanoTime() + maxOf(0L, timeoutSec.toLong()) * 1_000_000_000L
        var last: ScsiException? = null
        var first = true
        var acknowledgements = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw ScsiException("就绪等待已取消", -1, null, last, -1, -1, ScsiFault.CANCELLED)
            val left = (deadline - nanoTime() + 999_999L) / 1_000_000L
            // Keep the overall deadline, but do not start another BOT transaction on a
            // sub-poll residual budget: its CBW may succeed without time to drain CSW.
            val minimumProbeBudget = minOf(1000L, maxOf(1L, timeoutSec.toLong() * 1000L))
            if (!first && left < minimumProbeBudget) throw enrich("TEST UNIT READY", last!!)
            val commandTimeout = if (left > 0) minOf(left, TIMEOUT_CMD_MS.toLong()).toInt() else TIMEOUT_CMD_MS
            first = false
            try {
                transport!!.execute(tur, null, 0, commandTimeout)
                return
            } catch (e: ScsiException) {
                val acknowledge = initializing && e.canAcknowledgeInitialization() &&
                    acknowledgements < UNIT_ATTENTION_MAX_RETRY
                val transient = acknowledge || (e.fault == ScsiFault.COMMAND &&
                    e.senseKey() == 2 && e.asc() == 0x04)
                if (acknowledge) acknowledgements++
                if (!transient) throw enrich("TEST UNIT READY", e)
                if (e.senseKey() == 6) Log.i(TAG, "TUR: UNIT ATTENTION，继续轮询")
                last = e
                if (nanoTime() >= deadline) throw enrich("TEST UNIT READY", e)
                try {
                    pause(minOf(1000L, (deadline - nanoTime()) / 1_000_000L))
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ScsiException("就绪等待已取消", -1, null, e, -1, -1, ScsiFault.CANCELLED)
                }
            }
        }
    }

    @Throws(ScsiException::class)
    open fun setSpeedX(speedX: Int) {
        lastSpeedSetResult = executeSpeedRequest(speedX)
    }

    // Exclusive-worker state bridges the existing overridable Unit API to typed requests.
    private var lastSpeedSetResult: SpeedSetResult = SpeedSetResult.Accepted

    private fun executeSpeedRequest(speedX: Int): SpeedSetResult {
        require(speedX >= 0 && speedX.toLong() * 1764 / 10 <= 0xFFFE)
        val kbps = if (speedX == 0) 0xFFFF else (speedX.toLong() * 1764 / 10).toInt()
        val cdb = ByteArray(12)
        cdb[0] = 0xBB.toByte()
        cdb[2] = (kbps ushr 8).toByte()
        cdb[3] = kbps.toByte()
        return try {
            execWithRetry("SET CD SPEED", cdb, null, 0, TIMEOUT_CMD_MS)
            SpeedSetResult.Accepted
        } catch (error: ScsiException) {
            if (speedQueryTerminal(error)) throw error
            if (commandUnsupported(error)) SpeedSetResult.Unsupported(error) else SpeedSetResult.Failed(error)
        }
    }

    /** 0 means automatic maximum request, not zero kB/s and not 'leave unchanged'. */
    @Throws(ScsiException::class)
    open fun requestSpeed(speedX: Int): SpeedSetResult {
        require(speedX >= 0 && speedX.toLong() * 1764 / 10 <= 0xFFFE)
        lastSpeedSetResult = SpeedSetResult.Accepted
        setSpeedX(speedX)
        return lastSpeedSetResult
    }

    /** Caller is the exclusive device worker. Optional refusal does not invalidate a session. */
    @Throws(ScsiException::class)
    open fun querySpeedSnapshot(generation: Long): DriveSpeedSnapshot {
        var unknown: SpeedUnknownReason? = null
        fun query(name: String, cdb: ByteArray, length: Int): ByteArray? = try {
            execWithRetry(name, cdb, null, length, TIMEOUT_CMD_MS)
        } catch (error: ScsiException) {
            if (speedQueryTerminal(error)) throw error
            unknown = if (commandUnsupported(error)) SpeedUnknownReason.UNSUPPORTED else SpeedUnknownReason.QUERY_FAILED
            null
        }
        val mode10 = query("MODE SENSE(10)", byteArrayOf(0x5a,8,0x2a,0,0,0,0,2,0,0), 512)
        var mode = DriveSpeedParser.mode(mode10, true)
        var source: SpeedSource? = if (mode != null) SpeedSource.MODE_SENSE_10 else null
        if (mode == null) {
            val mode6 = query("MODE SENSE(6)", byteArrayOf(0x1a,8,0x2a,0,0xff.toByte(),0), 255)
            mode = DriveSpeedParser.mode(mode6, false)
            if (mode != null) source = SpeedSource.MODE_SENSE_6
            else if (mode10 != null || mode6 != null) unknown = SpeedUnknownReason.MALFORMED
        }
        val performance = query("GET PERFORMANCE(read)",
            byteArrayOf(0xac.toByte(),0x10,0,0,0,0,0,0,0,32,0,0), 520)
        val ranges = DriveSpeedParser.performance(performance)
        if (performance != null && ranges == null) unknown = SpeedUnknownReason.MALFORMED
        if (mode?.first == null && mode?.second == null && ranges.isNullOrEmpty() && unknown == null)
            unknown = SpeedUnknownReason.NO_REPORT
        return DriveSpeedSnapshot(generation, mode?.first, mode?.second, source,
            ranges ?: emptyList(), unknown)
    }

    private fun commandUnsupported(error: ScsiException): Boolean = error.fault == ScsiFault.COMMAND &&
        error.senseKey() == 5 && error.asc() in listOf(0x20, 0x24) && error.ascq() >= 0

    private fun speedQueryTerminal(error: ScsiException): Boolean = error.invalidatesMediaSession() ||
        error.fault in listOf(ScsiFault.CANCELLED, ScsiFault.PROTOCOL, ScsiFault.RECOVERY,
            ScsiFault.REMOVED, ScsiFault.TRANSPORT, ScsiFault.DEADLINE, ScsiFault.UNKNOWN)

    @Throws(ScsiException::class)
    open fun readToc(): Toc {
        val cdb = ByteArray(10)
        cdb[0] = 0x43
        cdb[7] = 0x03
        cdb[8] = 0x24
        val resp = execWithRetry("READ TOC", cdb, null, 0x0324, TIMEOUT_TOC_MS)
            ?: throw ScsiException("READ TOC 无数据")
        return Toc.parse(resp)
    }

    /** Exclusive TOC acquisition or borrowed preflight only. Two reads at most,
     * one shared budget. Never acknowledge unit attention against an installed TOC. */
    @Throws(ScsiException::class)
    internal fun probeSingleSession(snapshot: org.open2352.player.rip.verification.DiscSnapshot,
                                    current: () -> Boolean, permitted: () -> Boolean): SessionProof {
        if (initializing || !SessionInfo.candidate(snapshot)) return SessionProof.SKIPPED
        val deadline = nanoTime() + 3_000_000_000L
        for (format in 1 downTo 0) {
            val length = if (format == 1) 12 else 804
            val cdb = byteArrayOf(0x43, 0, format.toByte(), 0, 0, 0, 0, (length ushr 8).toByte(), length.toByte(), 0)
            checkCancelled(null)
            if (!current()) return SessionProof.STALE
            if (!permitted()) return SessionProof.SKIPPED
            val remaining = (deadline - nanoTime()) / 1_000_000L
            if (remaining < 1000L) return SessionProof.SKIPPED // Do not start BOT on a residual budget.
            val data = try {
                transport!!.execute(cdb, null, length, remaining.toInt())
            } catch (failure: ScsiException) {
                if (failure.invalidatesMediaSession() || failure.fault != ScsiFault.COMMAND) throw failure
                if (!current()) return SessionProof.STALE
                return if (commandUnsupported(failure)) SessionProof.UNSUPPORTED else SessionProof.FAILED
            }
            // A completed read can disprove the installed TOC even if cancellation
            // arrived during USB. Never let a cancelled UI hide that contradiction.
            val proof = if (format == 1) SessionInfo.parse(data, snapshot) else SessionInfo.matches(data, snapshot)
            if (proof == SessionProof.STALE || !current()) return SessionProof.STALE
            checkCancelled(null)
            if (proof != SessionProof.SINGLE) return proof
            if (!permitted() || nanoTime() >= deadline) return SessionProof.SKIPPED
        }
        return SessionProof.SINGLE
    }

    /** Called only by the exclusive playback worker after a broken BOT operation. */
    open fun recoverPlaybackTransport(timeoutMs: Int) {
        transport!!.resetRecovery(timeoutMs)
    }

    /** One READ CD command; caller owns retry, recovery and the remaining timeout. */
    @Throws(ScsiException::class)
    open fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
        require(lba >= 0) { "lba < 0: $lba" }
        require(sectors in 1..0xFFFFFF && sectors.toLong() * SECTOR_SIZE <= Int.MAX_VALUE) {
            "sectors 超出范围: $sectors"
        }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        val cdb = ByteArray(12)
        cdb[0] = 0xBE.toByte()
        cdb[1] = 0x04 // MMC READ CD: expected sector type CD-DA (001b in bits 4..2).
        cdb[2] = (lba ushr 24).toByte()
        cdb[3] = (lba ushr 16).toByte()
        cdb[4] = (lba ushr 8).toByte()
        cdb[5] = lba.toByte()
        cdb[6] = (sectors ushr 16).toByte()
        cdb[7] = (sectors ushr 8).toByte()
        cdb[8] = sectors.toByte()
        cdb[9] = 0x10
        val expected = sectors * SECTOR_SIZE
        val data = transport!!.execute(cdb, null, expected, timeoutMs)
        if (data == null || data.size != expected) {
            throw ScsiException("READ CD 数据不完整: ${data?.size ?: 0}/$expected", fault = ScsiFault.SHORT_DATA)
        }
        return data
    }

    @Throws(ScsiException::class)
    open fun readCd(lba: Int, sectors: Int): ByteArray {
        if (lba < 0) throw IllegalArgumentException("lba < 0: $lba")
        if (sectors < 1 || sectors > 255) throw IllegalArgumentException("sectors 超出范围: $sectors")
        val deadline = nanoTime() + TIMEOUT_READ_MS * 1_000_000L
        var last: ScsiException? = null
        for (attempt in 0..READ_CD_MAX_RETRY) {
            if (Thread.currentThread().isInterrupted) {
                throw ScsiException("读取已取消", -1, null, last, -1, -1, ScsiFault.CANCELLED)
            }
            var remaining = ((deadline - nanoTime() + 999_999) / 1_000_000).toInt()
            if (remaining <= 0) break
            if (attempt > 0 && last?.fault == ScsiFault.PROTOCOL) {
                try {
                    transport!!.resetRecovery(remaining)
                } catch (re: ScsiException) {
                    val recoveryFailure = ScsiException("USB_RECOVERY_FAILED after=" + (if (last == null) "unknown" else last.message),
                        re.status, re.sense, re, re.botStatus, re.scsiStatus,
                        if (re.fault == ScsiFault.UNKNOWN) ScsiFault.RECOVERY else re.fault)
                    if (last != null) recoveryFailure.addSuppressed(last)
                    throw recoveryFailure
                }
            }
            if (Thread.currentThread().isInterrupted) {
                throw ScsiException("读取已取消", -1, null, last, -1, -1, ScsiFault.CANCELLED)
            }
            remaining = ((deadline - nanoTime() + 999_999) / 1_000_000).toInt()
            if (remaining <= 0) break
            try {
                return readCdOnce(lba, sectors, remaining)
            } catch (e: ScsiException) {
                if (e.invalidatesMediaSession() ||
                    (e.fault !in listOf(ScsiFault.PROTOCOL, ScsiFault.SHORT_DATA) &&
                        !(e.fault == ScsiFault.COMMAND && (e.senseKey() == 3 ||
                            (e.senseKey() == 2 && e.asc() == 0x04) || e.senseKey() == 6)))) {
                    throw enrich("READ CD", e)
                }
                last = e
                if (e.senseKey() == 2 && attempt < READ_CD_MAX_RETRY) {
                    val waitMs = minOf(100L, (deadline - nanoTime()) / 1_000_000)
                    if (waitMs <= 0) break
                    try {
                        pause(waitMs)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ScsiException("读取已取消", -1, null, e, -1, -1, ScsiFault.CANCELLED)
                    }
                }
            }
        }
        if (nanoTime() >= deadline) {
            throw ScsiException("读取预算耗尽", -1, null, last, -1, -1, ScsiFault.DEADLINE)
        }
        throw enrich("READ CD", last ?: ScsiException("读取预算耗尽"))
    }

    /** Returns {trackNumber, absoluteLba}; SCSI failures or short responses return null. */
    open fun currentPosition(): IntArray? {
        val cdb = ByteArray(10)
        cdb[0] = 0x42
        cdb[2] = 0x40
        cdb[3] = 0x01
        cdb[8] = 16
        try {
            val resp = execWithRetry("READ SUB-CHANNEL", cdb, null, 16, TIMEOUT_CMD_MS)
            if (resp == null || resp.size < 11) return null
            val track = resp[5].toInt() and 0xFF
            val absLba = ((resp[7].toInt() and 0xFF) shl 24) or
                ((resp[8].toInt() and 0xFF) shl 16) or ((resp[9].toInt() and 0xFF) shl 8) or (resp[10].toInt() and 0xFF)
            return intArrayOf(track, absLba)
        } catch (e: ScsiException) {
            return null
        }
    }

    // Explicitly scoped to a backend with no installed snapshot; never enabled for playback/rip.
    private var initializing = false
    internal inline fun <T> beforeSnapshotInstalled(block: () -> T): T {
        check(!initializing)
        initializing = true
        try { return block() } finally { initializing = false }
    }

    private fun execWithRetry(cmdName: String, cdb: ByteArray, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int,
                              deadline: Long = nanoTime() + timeoutMs * 1_000_000L): ByteArray? {
        var firstFailure: ScsiException? = null
        for (attempt in 0..UNIT_ATTENTION_MAX_RETRY) {
            checkCancelled(firstFailure)
            val remaining = ((deadline - nanoTime() + 999_999L) / 1_000_000L).toInt()
            if (remaining <= 0) throw enrich(cmdName, firstFailure ?: ScsiException("命令预算耗尽", fault = ScsiFault.DEADLINE))
            checkCancelled(firstFailure)
            try {
                return transport!!.execute(cdb, dataOut, dataInLen, remaining)
            } catch (e: ScsiException) {
                if (firstFailure == null) firstFailure = e
                if (!initializing || !e.canAcknowledgeInitialization() || attempt == UNIT_ATTENTION_MAX_RETRY) {
                    throw enrich(cmdName, if (initializing && e.canAcknowledgeInitialization() &&
                        attempt == UNIT_ATTENTION_MAX_RETRY) firstFailure else e)
                }
                if (nanoTime() >= deadline) throw enrich(cmdName, firstFailure)
                // A TOC acknowledgement cannot install evidence until readiness is verified anew.
                if (cdb[0].toInt() and 255 == 0x43) {
                    checkCancelled(firstFailure)
                    val readyTimeout = ((deadline - nanoTime() + 999_999L) / 1_000_000L).toInt()
                    if (readyTimeout <= 0) throw enrich(cmdName, firstFailure)
                    checkCancelled(firstFailure)
                    try { transport!!.execute(ByteArray(6), null, 0, readyTimeout) }
                    catch (readyFailure: ScsiException) {
                        val failure = enrich("TEST UNIT READY", readyFailure)
                        retainTrigger(failure, firstFailure)
                        throw failure
                    }
                }
            }
        }
        throw enrich(cmdName, firstFailure!!)
    }

    private fun checkCancelled(previous: ScsiException?) {
        if (Thread.currentThread().isInterrupted) {
            throw ScsiException("命令已取消", -1, null, previous, -1, -1, ScsiFault.CANCELLED)
        }
    }

    private fun retainTrigger(failure: ScsiException, trigger: ScsiException) {
        fun reaches(start: Throwable, target: Throwable): Boolean {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            val pending = java.util.ArrayDeque<Throwable>(); pending.add(start)
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (next === target) return true
                if (!seen.add(next)) continue
                next.cause?.let { pending.add(it) }
                next.suppressed.forEach { pending.add(it) }
            }
            return false
        }
        if (!reaches(failure, trigger) && !reaches(trigger, failure)) failure.addSuppressed(trigger)
    }

    open fun close() { transport!!.close() }

    companion object {
        private const val TAG = "Open2352.Drive"
        const val SECTOR_SIZE = 2352
        private const val TIMEOUT_CMD_MS = 5000
        private const val TIMEOUT_TOC_MS = 10000
        private const val TIMEOUT_READ_MS = 20000
        private const val READ_CD_MAX_RETRY = 3
        private const val UNIT_ATTENTION_MAX_RETRY = 3

        private fun enrich(cmdName: String, e: ScsiException): ScsiException {
            val sb = StringBuilder(cmdName).append(" 失败: status=").append(e.status)
            if (e.sense != null) {
                sb.append(String.format(" senseKey=0x%02X ASC=0x%02X ASCQ=0x%02X", e.senseKey() and 0xFF, e.asc() and 0xFF, e.ascq() and 0xFF))
                val hint = senseHint(e.senseKey(), e.asc())
                if (hint != null) sb.append("（").append(hint).append("）")
            } else {
                sb.append(' ').append(e.message)
            }
            return ScsiException(sb.toString(), e.status, e.sense, e, e.botStatus, e.scsiStatus, e.fault)
        }

        private fun senseHint(senseKey: Int, asc: Int): String? {
            if (senseKey == 0x06 && (asc == 0x28 || asc == 0x29)) return "设备刚复位/上电，请重试"
            if (senseKey == 0x02 && asc == 0x3A) return "仓内无盘"
            if (senseKey == 0x02 && asc == 0x04) return "正在就绪"
            if (senseKey == 0x05) return "非法请求"
            return null
        }
    }
}

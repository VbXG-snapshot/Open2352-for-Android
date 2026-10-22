package org.open2352.player.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.ScsiFault
import org.open2352.player.scsi.ScsiTransport
/** USB Bulk-Only Transport. Public operations share the reentrant instance monitor. */
open class BotTransport @Throws(ScsiException::class) constructor(mgr: UsbManager?, dev: UsbDevice?) : ScsiTransport {
    /** Constructor acquired USB ownership but could not confirm its cleanup. */
    class UnsafeConstructionCleanup internal constructor(val primary: ScsiException, val cleanupFailure: Throwable) :
        ScsiException(primary.message, primary) {
        init { addSuppressed(cleanupFailure) }
    }

    private val conn: UsbDeviceConnection
    private val intf: UsbInterface
    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint
    private var tag = 0
    private var closed = false
    private var sensing = false
    private var logicalDeadline: Long? = null
    private var recoveryTrigger: Throwable? = null
    private var commandInFlight = false
    private fun remaining(cap: Int): Int {
        if (Thread.currentThread().isInterrupted) throw ScsiException("USB operation cancelled", fault = ScsiFault.CANCELLED)
        val left = (logicalDeadline ?: throw IllegalStateException("No logical deadline")) - SystemClock.elapsedRealtime()
        if (left <= 0) {
            throw ScsiException("USB operation deadline exhausted", fault = ScsiFault.DEADLINE)
        }
        return minOf(left, cap.toLong()).toInt()
    }

    init {
        if (mgr == null || dev == null) throw ScsiException("UsbManager/UsbDevice 为空")
        var foundIntf: UsbInterface? = null
        var foundIn: UsbEndpoint? = null
        var foundOut: UsbEndpoint? = null
        for (i in 0 until dev.interfaceCount) {
            val candidate = dev.getInterface(i)
            val endpoints = UsbCdDevice.bulkEndpoints(candidate) ?: continue
            foundIntf = candidate
            foundIn = endpoints.first
            foundOut = endpoints.second
            break
        }
        if (foundIntf == null) throw ScsiException("未找到带 bulk in/out 端点的 Mass Storage 接口")
        val c = mgr.openDevice(dev) ?: throw ScsiException("打开 USB 设备失败（可能未授权）")
        if (!c.claimInterface(foundIntf, true)) {
            val primary = ScsiException("claim USB 接口失败")
            try { c.close() } catch (cleanup: Throwable) { throw UnsafeConstructionCleanup(primary, cleanup) }
            throw primary
        }
        // Claiming an interface does not activate a nondefault alternate setting.
        if (foundIntf.alternateSetting != 0) {
            try {
                if (!c.setInterface(foundIntf)) throw ScsiException("USB alternate setting activation failed", fault = ScsiFault.TRANSPORT)
            } catch (activation: Throwable) {
                val primary = if (activation is ScsiException) activation else
                    ScsiException("USB alternate setting activation failed", activation)
                val cleanupFailures = ArrayList<Throwable>()
                try { c.releaseInterface(foundIntf) } catch (failure: Throwable) { cleanupFailures.add(failure) }
                try { c.close() } catch (failure: Throwable) { cleanupFailures.add(failure) }
                if (cleanupFailures.isNotEmpty()) {
                    // Own the aggregate; never mutate USB-supplied throwable graphs.
                    val cleanupFailure = IllegalStateException("USB alternate setting cleanup failed", cleanupFailures.first())
                    cleanupFailures.drop(1).filter { it !== cleanupFailures.first() }.forEach { cleanupFailure.addSuppressed(it) }
                    throw UnsafeConstructionCleanup(primary, cleanupFailure)
                }
                throw primary
            }
        }
        conn = c
        intf = foundIntf
        epIn = foundIn!!
        epOut = foundOut!!
    }

    @Synchronized
    @Throws(ScsiException::class)
    override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
        ensureOpen()
        if (cdb == null || cdb.isEmpty() || cdb.size > 16) throw ScsiException("非法 CDB")
        if (dataInLen < 0) throw ScsiException("Negative data transfer length")
        if (dataOut != null && dataInLen > 0) throw ScsiException("不支持双向数据阶段")
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        recoveryTrigger?.let {
            throw ScsiException("BOT reset recovery required", -1, null, it, -1, -1, ScsiFault.PROTOCOL).apply {
                transportStage = org.open2352.player.scsi.TransportFailureStage.RECOVERY_REQUIRED
            }
        }
        var failureStage = org.open2352.player.scsi.TransportFailureStage.CBW
        val previousDeadline = logicalDeadline
        logicalDeadline = minOf(previousDeadline ?: Long.MAX_VALUE, SystemClock.elapsedRealtime() + timeoutMs)
        try {
        val transferLen = dataOut?.size ?: dataInLen
        val myTag = ++tag
        sendCbw(cdb, transferLen, dataInLen > 0, myTag, timeoutMs)
        var data: ByteArray? = null
        var dataRead = 0
        if (dataOut != null) {
            failureStage = org.open2352.player.scsi.TransportFailureStage.DATA_OUT
            writeFully(dataOut, timeoutMs)
        } else if (dataInLen > 0) {
            failureStage = org.open2352.player.scsi.TransportFailureStage.DATA_IN
            val buf = ByteArray(dataInLen)
            dataRead = readDataIn(buf, timeoutMs)
            data = buf
        }
        // Only READ CD caps the status wait; other commands retain their execution time.
        val cswTimeout = if ((cdb[0].toInt() and 0xFF) == 0xBE) Math.min(timeoutMs, CSW_TIMEOUT_MS) else timeoutMs
        failureStage = org.open2352.player.scsi.TransportFailureStage.CSW
        val csw = readCsw(cswTimeout, myTag, transferLen)
        val residue = getLe32(csw, 8).toLong() and 0xFFFFFFFFL
        val status = csw[12].toInt() and 0xFF
        commandInFlight = false
        if (status != CSW_STATUS_GOOD) {
            val sense = try {
                if (sensing) null else requestSense()
            } catch (failure: ScsiException) {
                throw ScsiException("SCSI 命令失败, CSW status=$status; REQUEST SENSE 失败", status, null, failure, status, -1)
            }
            throw ScsiException("SCSI 命令失败, CSW status=$status", status, sense, null, status, -1)
        }
        if (data == null) return null
        val actual = minOf(dataRead, (dataInLen.toLong() - residue).toInt())
        return if (actual == data.size) data else data.copyOf(actual)
        } catch (failure: Throwable) {
            if (failure is ScsiException && failure.transportStage == org.open2352.player.scsi.TransportFailureStage.UNKNOWN)
                failure.transportStage = failureStage
            if (commandInFlight) {
                if (recoveryTrigger == null) recoveryTrigger = failure
                commandInFlight = false
            }
            throw failure
        } finally {
            logicalDeadline = previousDeadline
        }
    }

    @Synchronized
    @Throws(ScsiException::class)
    override fun resetRecovery() = resetRecovery(CONTROL_TIMEOUT_MS * 3)

    @Synchronized
    @Throws(ScsiException::class)
    override fun resetRecovery(timeoutMs: Int) {
        ensureOpen()
        require(timeoutMs > 0)
        val deadline = minOf(logicalDeadline ?: Long.MAX_VALUE, SystemClock.elapsedRealtime() + timeoutMs)
        fun remaining(stage: String): Int {
            if (Thread.currentThread().isInterrupted) throw ScsiException("恢复已取消 stage=$stage", fault = ScsiFault.CANCELLED)
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) throw ScsiException("恢复预算耗尽 stage=$stage", fault = ScsiFault.DEADLINE)
            return minOf(CONTROL_TIMEOUT_MS.toLong(), left).toInt()
        }
        val trigger = recoveryTrigger
        try {
            val r = conn.controlTransfer(0x21, 0xFF, 0, intf.id, null, 0, remaining("RESET"))
            if (r != 0) throw ScsiException("USB_RECOVERY_FAILED stage=RESET result=$r", fault = ScsiFault.RECOVERY)
            clearHaltChecked(epIn, "RECOVERY_CLEAR_IN", remaining("RECOVERY_CLEAR_IN"))
            clearHaltChecked(epOut, "RECOVERY_CLEAR_OUT", remaining("RECOVERY_CLEAR_OUT"))
            recoveryTrigger = null
        } catch (failure: Throwable) {
            if (trigger != null && failure !== trigger) failure.addSuppressed(trigger)
            if (recoveryTrigger == null) recoveryTrigger = failure
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val failures = ArrayList<Throwable>()
        try { conn.releaseInterface(intf) } catch (failure: Throwable) { failures.add(failure) }
        try { conn.close() } catch (failure: Throwable) { failures.add(failure) }
        if (failures.isNotEmpty()) {
            val aggregate = IllegalStateException("USB backend cleanup failed", failures.first())
            failures.drop(1).forEach { aggregate.addSuppressed(it) }
            throw aggregate
        }
    }

    @Throws(ScsiException::class)
    private fun sendCbw(cdb: ByteArray, transferLen: Int, dataIn: Boolean, myTag: Int, timeoutMs: Int) {
        val cbw = ByteArray(CBW_LEN)
        putLe32(cbw, 0, CBW_SIGNATURE)
        putLe32(cbw, 4, myTag)
        putLe32(cbw, 8, transferLen)
        cbw[12] = (if (dataIn) 0x80 else 0x00).toByte()
        cbw[13] = 0
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size)
        val budget = remaining(timeoutMs)
        commandInFlight = true
        val written = conn.bulkTransfer(epOut, cbw, 0, CBW_LEN, budget)
        if (written != CBW_LEN) throw ScsiException("USB_TRANSFER_FAILED stage=CBW result=$written expected=$CBW_LEN kind=UNKNOWN", fault = ScsiFault.TRANSPORT)
    }

    @Throws(ScsiException::class)
    private fun readDataIn(buf: ByteArray, timeoutMs: Int): Int {
        var off = 0
        while (off < buf.size) {
            val transferStart = SystemClock.elapsedRealtime()
            val packet = epIn.maxPacketSize
            val chunk = Math.max(packet, (16384 / packet) * packet)
            val requested = Math.min(buf.size - off, chunk)
            val r = conn.bulkTransfer(epIn, buf, off, requested, remaining(timeoutMs))
            if (r >= 0) {
                off += r
                // Short packets, including ZLP, terminate data without consuming the CSW.
                if (r < requested) break
                continue
            }
            val transferFailure = ScsiException("USB_TRANSFER_FAILED stage=DATA_IN result=$r", fault = ScsiFault.TRANSPORT)
            try {
                confirmedHalt(epIn, "DATA_IN", SystemClock.elapsedRealtime() - transferStart, timeoutMs)
                clearHaltChecked(epIn, "DATA_IN_CLEAR_HALT", remaining(CONTROL_TIMEOUT_MS))
                break
            } catch (failure: Throwable) {
                failure.addSuppressed(transferFailure)
                throw failure
            }
        }
        return off
    }

    @Throws(ScsiException::class)
    private fun readCsw(timeoutMs: Int, myTag: Int, transferLen: Int): ByteArray {
        val previousDeadline = logicalDeadline
        logicalDeadline = minOf(previousDeadline!!, SystemClock.elapsedRealtime() + timeoutMs)
        var firstFailure: ScsiException? = null
        try {
            val csw = ByteArray(CSW_LEN)
            for (attempt in 0..1) {
                val r = conn.bulkTransfer(epIn, csw, 0, CSW_LEN, remaining(timeoutMs))
                if (r == CSW_LEN) {
                    val sig = getLe32(csw, 0)
                    if (sig != CSW_SIGNATURE) throw ScsiException("CSW 签名错误: 0x" + Integer.toHexString(sig), fault = ScsiFault.PROTOCOL)
                    val cswTag = getLe32(csw, 4)
                    if (cswTag != myTag) throw ScsiException("CSW tag 不匹配: 期望 $myTag 实际 $cswTag", fault = ScsiFault.PROTOCOL)
                    val residue = getLe32(csw, 8).toLong() and 0xFFFFFFFFL
                    val status = csw[12].toInt() and 0xFF
                    if (status !in 0..2 || (status != CSW_STATUS_PHASE_ERROR && residue > transferLen.toLong())) {
                        throw ScsiException("USB_PROTOCOL_ERROR stage=CSW status=$status residue=$residue expected=$transferLen", status, null, null, status, -1, ScsiFault.PROTOCOL)
                    }
                    if (status == CSW_STATUS_PHASE_ERROR) {
                        throw ScsiException("BOT phase error", status, null, null, status, -1, ScsiFault.PROTOCOL)
                    }
                    return csw
                }
                if (r >= 0) throw ScsiException("USB_PROTOCOL_ERROR stage=CSW length=$r", fault = ScsiFault.PROTOCOL)
                if (attempt == 1) throw ScsiException("USB_TRANSFER_FAILED stage=CSW kind=REPEATED_HALT", -1, null, firstFailure, -1, -1, ScsiFault.PROTOCOL)
                firstFailure = ScsiException("USB_TRANSFER_FAILED stage=CSW result=$r kind=UNKNOWN", fault = ScsiFault.TRANSPORT)
                // Android's negative result does not identify STALL. Record evidence,
                // but status-transport bulk errors still get the one BOT clear/retry.
                try { confirmedHalt(epIn, "CSW", 0, timeoutMs) }
                catch (probe: ScsiException) {
                    if (probe.fault != ScsiFault.TRANSPORT) throw probe
                    firstFailure.addSuppressed(probe)
                }
                clearHaltChecked(epIn, "CSW_CLEAR_HALT", remaining(CONTROL_TIMEOUT_MS))
            }
            throw IllegalStateException("Unreachable CSW state")
        } catch (failure: Throwable) {
            if (firstFailure != null && failure !== firstFailure && failure.cause !== firstFailure) failure.addSuppressed(firstFailure)
            throw failure
        } finally {
            logicalDeadline = previousDeadline
        }
    }

    @Throws(ScsiException::class)
    private fun writeFully(buf: ByteArray, timeoutMs: Int) {
        var off = 0
        while (off < buf.size) {
            val packet = epOut.maxPacketSize
            val chunk = maxOf(packet, (16384 / packet) * packet)
            val requested = minOf(buf.size - off, chunk)
            val r = conn.bulkTransfer(epOut, buf, off, requested, remaining(timeoutMs))
            if (r > 0) { off += r; continue }
            val transferFailure = ScsiException("bulk out 传输失败 result=$r", fault = ScsiFault.TRANSPORT)
            if (r == 0) throw transferFailure
            try {
                confirmedHalt(epOut, "DATA_OUT", 0, timeoutMs)
                clearHaltChecked(epOut, "DATA_OUT_CLEAR_HALT", remaining(CONTROL_TIMEOUT_MS))
                return
            } catch (failure: ScsiException) {
                failure.addSuppressed(transferFailure)
                throw failure
            }
        }
    }

    private fun requestSense(): ByteArray? {
        sensing = true
        try {
            val cdb = byteArrayOf(0x03, 0, 0, 0, SENSE_LEN.toByte(), 0)
            return execute(cdb, null, SENSE_LEN, remaining(SENSE_TIMEOUT_MS))
        } finally {
            sensing = false
        }
    }

    @Throws(ScsiException::class)
    private fun clearHaltChecked(ep: UsbEndpoint, stage: String, timeoutMs: Int = CONTROL_TIMEOUT_MS) {
        val result = conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, timeoutMs)
        if (result != 0) throw ScsiException("USB_RECOVERY_FAILED stage=$stage endpoint=${ep.address} result=$result", fault = ScsiFault.RECOVERY)
    }

    @Throws(ScsiException::class)
    private fun confirmedHalt(ep: UsbEndpoint, stage: String, elapsed: Long, timeout: Int): Boolean {
        val status = ByteArray(2)
        val result = conn.controlTransfer(0x82, 0, 0, ep.address, status, 2, remaining(CONTROL_TIMEOUT_MS))
        val halted = if (result == 2) status[0].toInt() and 1 else -1
        if (halted == 1) return true
        val kind = if (halted < 0) "UNKNOWN_ENDPOINT_STATUS" else if (elapsed >= timeout) "TIMEOUT_SUSPECTED" else "UNKNOWN_NO_HALT"
        throw ScsiException("USB_TRANSFER_FAILED stage=$stage kind=$kind endpoint=${ep.address} elapsedMs=$elapsed statusResult=$result", fault = ScsiFault.TRANSPORT)
    }

    @Throws(ScsiException::class)
    private fun ensureOpen() {
        if (closed) throw ScsiException("BotTransport 已关闭", fault = ScsiFault.REMOVED)
    }

    private companion object {
        private const val CBW_SIGNATURE = 0x43425355
        private const val CSW_SIGNATURE = 0x53425355
        private const val CBW_LEN = 31
        private const val CSW_LEN = 13
        private const val CSW_STATUS_GOOD = 0
        private const val CSW_STATUS_PHASE_ERROR = 2
        private const val SENSE_LEN = 18
        private const val CONTROL_TIMEOUT_MS = 1000
        private const val SENSE_TIMEOUT_MS = 5000
        private const val CSW_TIMEOUT_MS = 1000

        fun putLe32(buf: ByteArray, off: Int, v: Int) {
            buf[off] = v.toByte()
            buf[off + 1] = (v shr 8).toByte()
            buf[off + 2] = (v shr 16).toByte()
            buf[off + 3] = (v shr 24).toByte()
        }
        fun getLe32(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or ((buf[off + 3].toInt() and 0xFF) shl 24)
    }
}

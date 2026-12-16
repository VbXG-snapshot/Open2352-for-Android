// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.repair

import java.util.zip.CRC32
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.ctdb.CtdbWindow
import org.open2352.player.rip.verification.ctdb.CtdbWindow.Companion.LANES
import org.open2352.player.rip.verification.ctdb.CtdbWindow.Companion.MAX_REPAIR_OFFSET
import org.open2352.player.rip.verification.ctdb.CtdbWindow.Companion.ROW_BYTES
import org.open2352.player.rip.verification.repair.CtdbRsDecoder.Companion.ROOTS

/** Offline CUETools 2.2.6 profile. Input is a full Syndrome2Bytes matrix, NOT
 * parity bytes, compressed payloads, an offset-finding record or response XML.
 * The caller supplies stable, reopenable INDEX 01 PCM and a bound reference. */
object CtdbRecovery {
    const val SYNDROME_BYTES = ROW_BYTES * ROOTS

    /** Absolute byte position in concatenated PCM and unsigned little-endian 16-bit XOR. */
    data class Patch(val byteOffset: Long, val xorMask: Int)

    fun recover(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>, reference: ByteArray,
                targetCrc: Long, cancellation: VerificationCancellation): List<Patch>? =
        recover(layout, sources, reference, targetCrc, 0, cancellation)

    /** Sorted, CRC-checked proposal, never writes to supplied sources. Empty means agreement;
     * null means unsupported, incomplete or inconsistent. Always recheck a staged copy. */
    fun recover(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>, reference: ByteArray,
                targetCrc: Long, offsetFrames: Int, cancellation: VerificationCancellation): List<Patch>? {
        cancellation.checkActive()
        if (reference.size != SYNDROME_BYTES || targetCrc !in 0..0xffffffffL) return null
        val window = recoveryWindow(layout, offsetFrames) ?: return null
        val expected = reference.copyOf()
        val actual = evaluate(window, sources, cancellation) ?: return null
        val patches = ArrayList<Patch>()
        val delta = IntArray(ROOTS)
        val decoder = CtdbRsDecoder()
        for (lane in 0 until LANES) {
            if (lane % 256 == 0) cancellation.checkActive()
            for (k in delta.indices) {
                val index = k * LANES + lane
                delta[k] = actual[index] xor expected.word(index * 2)
            }
            if (delta.all { it == 0 }) continue
            val errors = decoder.decode(delta, window.rows, cancellation) ?: return null
            for (error in errors) patches.add(Patch(window.byteOffset(error.row, lane), error.xorMask))
        }
        patches.sortBy { it.byteOffset }
        val crc = CRC32()
        var next = 0
        val complete = window.scan(sources, cancellation) { row, bytes ->
            val base = window.byteOffset(row, 0)
            while (next < patches.size && patches[next].byteOffset < base + ROW_BYTES) {
                val patch = patches[next++]
                val i = (patch.byteOffset - base).toInt()
                bytes[i] = (bytes[i].toInt() xor patch.xorMask).toByte()
                bytes[i + 1] = (bytes[i + 1].toInt() xor (patch.xorMask ushr 8)).toByte()
            }
            crc.update(bytes)
        }
        return patches.takeIf { complete && next == patches.size && crc.value == targetCrc }
    }

    fun syndrome(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                 cancellation: VerificationCancellation): ByteArray? = syndrome(layout, sources, 0, cancellation)

    /** Raw little-endian moment-major syndrome, useful for offline interoperability checks. */
    fun syndrome(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                 offsetFrames: Int, cancellation: VerificationCancellation): ByteArray? {
        cancellation.checkActive()
        val window = recoveryWindow(layout, offsetFrames) ?: return null
        val values = evaluate(window, sources, cancellation) ?: return null
        return ByteArray(SYNDROME_BYTES) { (values[it / 2] ushr (8 * (it % 2))).toByte() }
    }

    private fun recoveryWindow(layout: VerificationDiscLayout, offsetFrames: Int): CtdbWindow? {
        if (offsetFrames !in -MAX_REPAIR_OFFSET..MAX_REPAIR_OFFSET) return null
        return CtdbWindow.create(layout, offsetFrames)?.takeIf { it.rows <= CtdbRsDecoder.MAX_ROWS }
    }

    private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8)

    private fun evaluate(window: CtdbWindow, sources: Map<Int, CompletedPcmAccess>,
                         cancellation: VerificationCancellation): IntArray? {
        val moments = IntArray(ROOTS * LANES)
        val words = IntArray(LANES)
        val complete = window.scan(sources, cancellation) { _, bytes ->
            for (i in words.indices) words[i] = bytes.word(2 * i)
            for (k in 0 until ROOTS) {
                val table = CtdbRsDecoder.high[k]
                val base = k * LANES
                for (i in words.indices) {
                    val old = moments[base + i]
                    moments[base + i] = table[old ushr 8] xor ((old and 255) shl k) xor words[i]
                }
            }
        }
        return moments.takeIf { complete }
    }
}

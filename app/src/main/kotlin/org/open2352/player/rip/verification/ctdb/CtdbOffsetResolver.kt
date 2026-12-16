// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.repair.CtdbRsDecoder

/** Infer signed source frames from the XML lane-zero syndrome, even when the full
 * disc CRC has no match. The caller checks clean matches before offering recovery.
 * Our sign is the negative of CUETools FindOffset's actualOffset. */
object CtdbOffsetResolver {
    fun resolve(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                locator: ByteArray, cancellation: VerificationCancellation,
                xmlStride: Int = CtdbWindow.STRIDE_FRAMES, npar: Int = CtdbRsDecoder.ROOTS): Int? {
        cancellation.checkActive()
        if (!CtdbParity.supports(xmlStride, npar) || locator.size != npar * 2) return null
        return resolveBatch(layout, sources, mapOf(0L to locator), cancellation).offsets[0L]
    }

    // One budget per comparison, never multiplied by the number of presses. The
    // 256-record cap bounds BM calls; only actual higher-degree Chien probes count.
    private const val MAX_SEARCH_POSITIONS = 32_000_000
    private const val DEADLINE_NANOS = 180_000_000_000L
    private class Deadline : RuntimeException()
    internal data class Batch(val offsets: Map<Long, Int> = emptyMap(), val limitation: String? = null)
    private const val STRIDE = CtdbWindow.STRIDE_FRAMES
    private const val COLUMNS = 2 * STRIDE - 1

    /** One job and the only supported profile (5880, 8). Equal witnesses share work,
     * never grants. Limits discard partial offsets, never the earlier CRC comparison.
     * User cancellation and access revocation must still propagate to the caller. */
    internal fun resolveBatch(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                              locators: Map<Long, ByteArray>, cancellation: VerificationCancellation,
                              nanoTime: () -> Long = System::nanoTime): Batch {
        cancellation.checkActive()
        if (locators.isEmpty()) return Batch()
        val limited = Batch(limitation = "定位计算已达上限，保留 CRC 比对结果，未提供修复候选")
        if (locators.size > CtdbDirectLimits.ENTRIES) return limited
        val window = CtdbWindow.create(layout, 0)
        if (window == null || window.rows > CtdbRsDecoder.MAX_ROWS || locators.values.any { it.size != 2 * CtdbRsDecoder.ROOTS }) {
            return Batch(limitation = "定位参数不受支持")
        }
        val start = nanoTime()
        val active = VerificationCancellation {
            cancellation.checkActive()
            if (nanoTime() - start >= DEADLINE_NANOS) throw Deadline()
            false
        }
        return try {
            val groups = locators.entries.groupBy { (_, locator) ->
                active.checkActive()
                java.nio.ByteBuffer.wrap(locator.copyOf()) // content equality; never advance position
            }
            val moments = scan(window, sources, active) ?: return Batch(limitation = "定位音频覆盖不足")
            val offsets = mutableMapOf<Long, Int>()
            for ((key, records) in groups) {
                active.checkActive()
                val offset = moments.resolve(key.array(), active) ?: continue
                for (record in records) offsets[record.key] = offset
            }
            active.checkActive()
            Batch(offsets)
        } catch (_: Deadline) {
            limited
        } catch (_: CtdbRsDecoder.SearchLimit) {
            limited
        }
    }

    private fun scan(window: CtdbWindow, sources: Map<Int, CompletedPcmAccess>,
                     cancellation: VerificationCancellation): Moments? {
        // Each stereo frame's left sample is a possible lane zero. Negative offsets
        // start one row earlier; positive offsets start in the first protected row.
        // Accumulate both sets concurrently without seeking or materializing the disc.
        val actual = Array(CtdbRsDecoder.ROOTS) { IntArray(COLUMNS) }
        val words = IntArray(STRIDE)
        val complete = window.scan(sources, cancellation, precedingRow = true) { row, bytes ->
            for (i in words.indices) {
                words[i] = (bytes[4 * i].toInt() and 255) or ((bytes[4 * i + 1].toInt() and 255) shl 8)
            }
            for (k in actual.indices) {
                val table = CtdbRsDecoder.high[k]
                val moments = actual[k]
                if (row >= 0) for (i in words.indices) {
                    val old = moments[i]
                    moments[i] = table[old ushr 8] xor ((old and 255) shl k) xor words[i]
                }
                if (row < window.rows - 1) for (i in 1 until STRIDE) {
                    val index = STRIDE - 1 + i
                    val old = moments[index]
                    moments[index] = table[old ushr 8] xor ((old and 255) shl k) xor words[i]
                }
            }
        }
        return if (complete) Moments(window.rows, actual) else null
    }

    /** Worker-local workspace. Holds neither a PCM source nor an unbounded result cache. */
    private class Moments(private val rows: Int, private val actual: Array<IntArray>) {
        private val decoder = CtdbRsDecoder(MAX_SEARCH_POSITIONS)
        private val delta = IntArray(CtdbRsDecoder.ROOTS)

        fun resolve(locator: ByteArray, cancellation: VerificationCancellation): Int? {
            val expected = IntArray(delta.size) { i ->
                (locator[2 * i].toInt() and 255) or ((locator[2 * i + 1].toInt() and 255) shl 8)
            }
            // Reserve one error of headroom for localization. Even an exact lane zero
            // cannot disprove a second offset with correctable damage in that lane.
            val maxErrors = delta.size / 2 - 1
            var offset: Int? = null
            for (column in 0 until COLUMNS) {
                if (column % 128 == 0) cancellation.checkActive()
                for (k in delta.indices) delta[k] = actual[k][column] xor expected[k]
                decoder.decode(delta, rows, cancellation, maxErrors) ?: continue
                if (offset != null) return null
                offset = if (column < STRIDE) column else column - COLUMNS
            }
            return offset
        }
    }
}

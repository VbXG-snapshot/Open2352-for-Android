// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.nio.ByteOrder
import org.open2352.player.rip.verification.repair.CtdbRsDecoder

/** Provisional offline 2.2.6 profile only. The v3 hasparity *download* is already
 * serialized in moment-major order. XML evidence is never a recovery payload. */
object CtdbParity {
    enum class Source { HASPARITY_SYNDROME_V3, XML_LOCATOR, LEGACY_PARITY }

    class Matrix internal constructor(val recordId: Long, val laneCount: Int, val npar: Int, bytes: ByteArray) {
        private val raw = bytes.copyOf()
        val bytes get() = raw.copyOf()
        val byteOrder: ByteOrder get() = ByteOrder.LITTLE_ENDIAN
    }

    fun supports(xmlStride: Int, npar: Int): Boolean =
        xmlStride == CtdbWindow.STRIDE_FRAMES && npar == CtdbRsDecoder.ROOTS

    /** recordId is the selected record; payloadRecordId is the independently bound
     * download identity, not an ID inferred from bytes or from a matching disc CRC. */
    fun toSyndrome(recordId: Long, payloadRecordId: Long, xmlStride: Int, npar: Int,
                   locator: ByteArray, payload: ByteArray, source: Source): Matrix? {
        if (source != Source.HASPARITY_SYNDROME_V3 || recordId <= 0 || payloadRecordId != recordId ||
            !supports(xmlStride, npar) || locator.size != npar * 2) return null
        val lanes = xmlStride * 2L
        if (payload.size.toLong() != lanes * 2L * npar) return null
        val matrix = Matrix(recordId, lanes.toInt(), npar, payload)
        val bytes = matrix.bytes
        for (k in 0 until npar) {
            val start = k * matrix.laneCount * 2
            if (bytes[start] != locator[2 * k] || bytes[start + 1] != locator[2 * k + 1]) return null
        }
        return matrix
    }
}

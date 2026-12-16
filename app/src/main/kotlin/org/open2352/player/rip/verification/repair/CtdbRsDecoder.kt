// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.repair

import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.checkActive

/** One reusable workspace per worker. S[k] = sum E[r] * X[r]^k, starting at k = 0,
 * with X[r] = alpha^(rows-1-r). There are no transmitted parity positions to patch. */
internal class CtdbRsDecoder(private var remainingPositions: Int = Int.MAX_VALUE) {
    data class Error(val row: Int, val xorMask: Int)
    class SearchLimit : RuntimeException()

    private val locator = IntArray(ROOTS + 1)
    private val prior = IntArray(ROOTS + 1)
    private val saved = IntArray(ROOTS + 1)
    private val evaluator = IntArray(ROOTS / 2)
    private val check = IntArray(ROOTS)

    fun decode(s: IntArray, rows: Int, cancellation: VerificationCancellation,
               maxErrors: Int = ROOTS / 2): List<Error>? {
        cancellation.checkActive()
        if (s.size != ROOTS || rows !in 1..MAX_ROWS || maxErrors !in 0..ROOTS / 2 || s.any { it !in 0..ORDER }) return null
        if (s.all { it == 0 }) return emptyList()

        // Berlekamp–Massey: each discrepancy updates the recurrence for the next moment.
        locator.fill(0); locator[0] = 1
        prior.fill(0); prior[0] = 1
        var degree = 0
        var shift = 1
        var scale = 1
        for (i in s.indices) {
            var discrepancy = s[i]
            for (j in 1..degree) discrepancy = discrepancy xor mul(locator[j], s[i - j])
            if (discrepancy != 0) {
                val factor = div(discrepancy, scale)
                locator.copyInto(saved)
                for (j in shift..ROOTS) locator[j] = locator[j] xor mul(factor, prior[j - shift])
                if (2 * degree <= i) {
                    degree = i + 1 - degree
                    if (degree > maxErrors) return null
                    saved.copyInto(prior)
                    scale = discrepancy
                    shift = 0
                }
            }
            shift++
        }
        if (degree == 0 || locator[degree] == 0) return null

        // Omega = S * locator reduced modulo z^npar. All terms >= degree must vanish.
        for (i in s.indices) {
            var value = s[i]
            for (j in 1..minOf(i, degree)) value = value xor mul(locator[j], s[i - j])
            if (i < degree) evaluator[i] = value else if (value != 0) return null
        }
        // A degree-one locator already determines its only position. Validate the
        // complete moment sequence above and reject roots outside the shortened code.
        if (degree == 1) {
            val power = log[locator[1]]
            return if (power >= rows || evaluator[0] == 0) null
                else listOf(Error(rows - 1 - power, evaluator[0]))
        }
        val errors = ArrayList<Error>(degree)
        check.fill(0)
        // Chien search visits only this shortened block. At z = 1/X the Forney
        // magnitude is Omega(z) / (z * locator'(z)), since the first root is 1.
        for (power in 0 until rows) {
            if (power % 1024 == 0) cancellation.checkActive()
            if (remainingPositions == 0) throw SearchLimit()
            remainingPositions--
            val z = exp[ORDER - power]
            var value = locator[degree]
            for (j in degree - 1 downTo 0) value = mul(value, z) xor locator[j]
            if (value != 0) continue
            var numerator = 0
            var derivative = 0
            for (j in degree downTo 1) {
                numerator = mul(numerator, z) xor evaluator[j - 1]
                derivative = mul(derivative, z) xor (if (j and 1 != 0) locator[j] else 0)
            }
            if (derivative == 0 || numerator == 0) return null
            val mask = div(numerator, mul(z, derivative))
            errors.add(Error(rows - 1 - power, mask))
            var moment = mask
            for (i in check.indices) {
                check[i] = check[i] xor moment
                moment = mul(moment, exp[power])
            }
            if (errors.size == degree) break
        }
        return errors.takeIf { it.size == degree && check.contentEquals(s) }
    }

    companion object {
        const val ROOTS = 8
        private const val ORDER = 65535
        const val MAX_ROWS = ORDER - ROOTS
        // GF(2^16), alpha = x modulo x^16 + x^12 + x^3 + x + 1.
        private val log = IntArray(ORDER + 1)
        private val exp = IntArray(ORDER * 2).also { table ->
            var x = 1
            repeat(ORDER) { i ->
                log[x] = i
                table[i] = x
                table[i + ORDER] = x
                x = twice(x)
            }
        }
        private fun twice(value: Int) = (value shl 1) xor if (value < 0x8000) 0 else 0x1100b
        private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]
        private fun div(a: Int, b: Int) = exp[log[a] + ORDER - log[b]]

        // For k <= 7 only the upper byte needs reduction in multiplication by x^k.
        val high = Array(ROOTS) { k -> IntArray(256) { byte ->
            var x = byte shl 8
            repeat(k) { x = twice(x) }
            x
        } }
    }
}

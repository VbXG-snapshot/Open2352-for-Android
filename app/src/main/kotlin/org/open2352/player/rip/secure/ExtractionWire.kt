// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** Primitive protocol v2, four little-bit-order planes: observed/resolved/local/qualified.
 * Sets are read-only bitmap views, never boxed track-size HashSets. */
internal class CompactLbaSet(private val begin: Int, private val end: Int,
    private val bytes: ByteArray, private val offset: Int) : AbstractSet<Int>() {
    override fun contains(element: Int): Boolean {
        if (element < begin || element >= end) return false
        val index = element - begin
        return (bytes[offset + index / 8].toInt() and (1 shl (index % 8))) != 0
    }
    override val size: Int = (0 until (end - begin + 7) / 8).sumOf {
        Integer.bitCount(bytes[offset + it].toInt() and 255)
    }
    override fun iterator(): Iterator<Int> = object : Iterator<Int> {
        private var next = begin
        private fun seek() { while (next < end && !contains(next)) next++ }
        override fun hasNext(): Boolean { seek(); return next < end }
        override fun next(): Int { seek(); if (next >= end) throw NoSuchElementException(); return next++ }
    }
}
object ExtractionWire {
    /** Optional debug envelope v3 contains unchanged v2 metadata/planes plus this v1 extension.
     * 32 snapshots, 15 numeric fields each; discarded snapshots never imply track coverage. */
    fun decodeDiagnostics(wire: LongArray, begin: Int, end: Int): LongArray {
        require(begin >= 0 && end > begin && wire.size >= 3 && wire[0] == 1L &&
            wire[1] in 0..32 && wire[2] in 0..Int.MAX_VALUE.toLong())
        require(wire.size == 3 + wire[1].toInt() * 15)
        for (offset in 3 until wire.size step 15) {
            require(wire[offset] in begin.toLong() until end.toLong())
            val count = wire[offset + 1].toInt()
            require(wire[offset + 1] in 0..4 && wire[offset + 2] in 0..maxOf(0, count - 1).toLong() &&
                wire[offset + 3] in 0..1 && wire[offset + 4] in 0..1 &&
                wire[offset + 5] in 0..64 && wire[offset + 6] in 0..64)
            if (count == 0) require(wire[offset + 3] == 0L)
            if (wire[offset + 4] == 0L) require(wire[offset + 5] == 0L && wire[offset + 6] == 0L)
            for (candidate in 0..3) {
                val observations = wire[offset + 7 + candidate * 2]
                val epochs = wire[offset + 8 + candidate * 2]
                require(observations in 0..8 && epochs in 0..8 && epochs <= observations)
                if (candidate >= count) require(observations == 0L && epochs == 0L)
            }
        }
        return wire.copyOf()
    }
    const val VERSION = 2
    const val MAX_SECTORS = 1_000_000
    @JvmStatic fun decode(wire: LongArray, evidence: ByteArray): TrackQualityReport {
        require(wire.size == 17 && wire[0] == VERSION.toLong())
        require(wire.all { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() })
        val policy = PublicationPolicy.fromWire(wire[1].toInt())
        require(wire[7] >= 0 && wire[8] > wire[7] && wire[8] - wire[7] <= MAX_SECTORS)
        require(wire[9] in 0..1 && wire[10] in 0..2 && wire[11] in 0..2 && wire[12] >= 0 &&
            wire[13] in 0..4 && wire[14] in 0..1 && wire[15] in 0..3 && wire[16] in 0..3)
        val begin = wire[7].toInt(); val end = wire[8].toInt()
        val width = (end - begin + 7) / 8
        require(evidence.size == width * 4)
        for (i in 0 until width) {
            val observed = evidence[i].toInt() and 255
            val resolved = evidence[width + i].toInt() and 255
            val local = evidence[2 * width + i].toInt() and 255
            val qualified = evidence[3 * width + i].toInt() and 255
            require((resolved and observed) == resolved && (local or qualified) == resolved && (local and qualified) == 0)
        }
        val remainder = (end - begin) % 8
        if (remainder != 0) for (plane in 0..3)
            require((evidence[(plane + 1) * width - 1].toInt() and 255) ushr remainder == 0)
        val storage = evidence.copyOf()
        val local = CompactLbaSet(begin, end, storage, width * 2)
        val qualified = CompactLbaSet(begin, end, storage, width * 3)
        val basis = if (local.isNotEmpty()) RecoveryBasis.LocalObservations
            else if (qualified.isNotEmpty()) RecoveryBasis.QualifiedEpochs else RecoveryBasis.None
        val errors = AudioErrorEvidence(CompactLbaSet(begin, end, storage, 0),
            CompactLbaSet(begin, end, storage, width), basis, begin, end, wire[12].toInt(), local, qualified)
        val assessment = CacheAssessment(execution = ProbeExecution.entries.single { it.wireId == wire[13].toInt() },
            methodVersion = wire[14].toInt(), suggestedStrategy = CacheStrategy.entries.single { it.wireId == wire[15].toInt() })
        val report = TrackQualityReport(wire[2].toInt(), wire[3].toInt(), wire[4].toInt(), wire[5].toInt(),
            wire[6].toInt(), wire[9] == 1L, errors, policy, assessment, wire[16].toInt())
        require(wire[10].toInt() == report.consistency.wireId)
        require(wire[11].toInt() == basis.wireId || wire[3] != 0L || wire[9] == 0L)
        return report
    }
}

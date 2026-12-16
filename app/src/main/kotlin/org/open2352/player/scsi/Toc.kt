package org.open2352.player.scsi

import org.open2352.player.rip.verification.DiscSnapshot
import org.open2352.player.rip.verification.TocDescriptor

/** READ TOC format 0, MSF=0 response, preserving descriptor order and boundaries. */
open class Toc private constructor(@JvmField val tracks: MutableList<Track>, val discSnapshot: DiscSnapshot) {
    // A legacy audio-only list cannot establish a trusted physical disc layout.
    private constructor(tracks: MutableList<Track>) : this(tracks, DiscSnapshot(0, 0, false, emptyList()))
    open class Track(
        @JvmField val number: Int,
        @JvmField val startLba: Int,
        @JvmField val endLba: Int,
        @JvmField val audio: Boolean
    ) {
        open fun durationSeconds(): Int = (endLba - startLba) / SECTORS_PER_SECOND
    }

    @JvmField var firstTrack: Int = 0
    @JvmField var lastTrack: Int = 0
    @JvmField var leadOutLba: Int = 0

    // Set only by an exclusive acquisition worker before publication. Parsing a
    // format-0 response, even identical bytes, never manufactures this evidence.
    private class SessionBinding(val generation: Long, val revision: Long, val current: () -> Boolean)
    @Volatile private var sessionBinding: SessionBinding? = null

    internal fun bindSingleSession(generation: Long, revision: Long, current: () -> Boolean) {
        require(generation > 0 && revision > 0)
        sessionBinding = SessionBinding(generation, revision, current)
    }

    internal fun hasSingleSessionProof(generation: Long?, revision: Long): Boolean {
        val binding = sessionBinding ?: return false
        return binding.generation == generation && binding.revision == revision && binding.current()
    }

    open fun trackCount(): Int = tracks.size
    open fun getTrack(index: Int): Track = tracks[index]

    companion object {
        private const val SECTORS_PER_SECOND = 75

        @JvmStatic fun parse(response: ByteArray?): Toc {
            if (response == null || response.size < 4) {
                throw IllegalArgumentException("TOC 响应过短: " + (response?.size ?: 0))
            }
            val dataLen = ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
            val avail = minOf(dataLen - 2, response.size - 4)
            if (avail < 8) throw IllegalArgumentException("TOC 不含描述符")
            fun unsigned(index: Int) = response[index].toInt() and 0xFF
            val descriptors = List(avail / 8) { i ->
                val off = 4 + i * 8
                TocDescriptor(unsigned(off), unsigned(off + 1), unsigned(off + 2),
                    unsigned(off + 3), be32(response, off + 4))
            }
            val snapshot = DiscSnapshot(unsigned(2), unsigned(3),
                responseComplete = avail == dataLen - 2 && avail % 8 == 0,
                descriptors = descriptors)
            val toc = Toc(ArrayList(), snapshot)
            toc.firstTrack = snapshot.firstTrack
            toc.lastTrack = snapshot.lastTrack
            toc.leadOutLba = snapshot.leadOutLba
            for ((index, descriptor) in descriptors.withIndex()) {
                if (!descriptor.audio) continue
                val end = descriptors.getOrNull(index + 1)?.startLba ?: snapshot.leadOutLba
                toc.tracks.add(Track(descriptor.number, descriptor.startLba, end, true))
            }
            return toc
        }

        private fun be32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
    }
}

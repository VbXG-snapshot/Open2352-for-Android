package org.open2352.player.scsi

/** READ TOC format 0, MSF=0 response, preserving descriptor order and boundaries. */
open class Toc private constructor(@JvmField val tracks: MutableList<Track>) {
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
            val descCount = avail / 8
            val numbers = IntArray(descCount)
            val starts = IntArray(descCount)
            val audio = BooleanArray(descCount)
            var leadOut = 0
            for (i in 0 until descCount) {
                val off = 4 + i * 8
                val control = response[off + 1].toInt() and 0x0F
                numbers[i] = response[off + 2].toInt() and 0xFF
                starts[i] = be32(response, off + 4)
                audio[i] = (control and 0x04) == 0
                if (numbers[i] == 0xAA) leadOut = starts[i]
            }
            val toc = Toc(ArrayList(descCount))
            toc.firstTrack = response[2].toInt() and 0xFF
            toc.lastTrack = response[3].toInt() and 0xFF
            if (leadOut == 0 && descCount > 0) leadOut = starts[descCount - 1]
            toc.leadOutLba = leadOut
            for (i in 0 until descCount) {
                if (numbers[i] == 0xAA || !audio[i]) continue
                val end = if (i + 1 < descCount) starts[i + 1] else leadOut
                toc.tracks.add(Track(numbers[i], starts[i], end, true))
            }
            return toc
        }

        private fun be32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
    }
}

package org.open2352.player.scsi

/** Device reports, never throughput measurements or a discrete supported-speed table. */
enum class SpeedSource { MODE_SENSE_10, MODE_SENSE_6, GET_PERFORMANCE }
enum class SpeedUnknownReason { UNSUPPORTED, MALFORMED, NO_REPORT, QUERY_FAILED }
data class ReadPerformanceRange(val startLba: Long, val endLba: Long,
    val startKbps: Long, val endKbps: Long)

/** All collections are defensive read-only copies; generation belongs to the media owner. */
class DriveSpeedSnapshot(
    val generation: Long,
    val maximumReadKbps: Long? = null,
    val currentReadKbps: Long? = null,
    val modeSource: SpeedSource? = null,
    ranges: List<ReadPerformanceRange> = emptyList(),
    val unknownReason: SpeedUnknownReason? = null
) {
    val ranges: List<ReadPerformanceRange> = java.util.Collections.unmodifiableList(ArrayList(ranges))
    // Nominal range endpoints and legacy maximum/current fields cannot prove discrete support.
    val supportedReadKbps: List<Long> = emptyList()
}

sealed class SpeedSetResult {
    object Accepted : SpeedSetResult()
    data class Unsupported(val error: ScsiException) : SpeedSetResult()
    data class Failed(val error: ScsiException) : SpeedSetResult()
}

/** Original parsers from public MMC-3 r10g 6.3.11 / MMC-6 r02g 6.7.3.2. */
internal object DriveSpeedParser {
    private fun u8(data: ByteArray, offset: Int) = data[offset].toInt() and 255
    private fun u16(data: ByteArray, offset: Int) = (u8(data, offset) shl 8) or u8(data, offset + 1)
    private fun u32(data: ByteArray, offset: Int): Long =
        (0..3).fold(0L) { value, index -> (value shl 8) or u8(data, offset + index).toLong() }

    fun mode(data: ByteArray?, ten: Boolean): Pair<Long?, Long?>? {
        if (data == null) return null
        val header = if (ten) 8 else 4
        if (data.size < header) return null
        val declared = if (ten) u16(data, 0) + 2 else u8(data, 0) + 1
        val limit = minOf(data.size, declared)
        if (limit < header) return null
        val blocks = if (ten) u16(data, 6) else u8(data, 3)
        var offset = header + blocks
        if (offset > limit) return null
        while (offset < limit) {
            if (limit - offset < 2) return null
            val subpage = u8(data, offset) and 0x40 != 0
            val pageHeader = if (subpage) 4 else 2
            if (limit - offset < pageHeader) return null
            val pageLength = if (subpage) u16(data, offset + 2) else u8(data, offset + 1)
            val end = offset + pageHeader + pageLength
            if (end > limit) return null
            if (u8(data, offset) and 0x3f == 0x2a && !subpage) {
                if (end - offset < 16) return null
                val maximum = u16(data, offset + 8).toLong().takeIf { it > 0 && it < 65535 }
                val current = u16(data, offset + 14).toLong().takeIf { it > 0 && it < 65535 }
                return Pair(maximum, current)
            }
            offset = end
        }
        return null
    }

    fun performance(data: ByteArray?, type: Int = 0): List<ReadPerformanceRange>? {
        if (type != 0 || data == null || data.size < 8 || data.size > 520) return null
        // Header Write/Except flags must match nominal read; type 03 is never parsed here.
        if (u8(data, 4) and 3 != 0) return null
        val declared = u32(data, 0) + 4
        if (declared < 8 || (declared - 8) % 16 != 0L) return null
        val limit = minOf(data.size.toLong(), declared).toInt()
        if ((limit - 8) % 16 != 0) return null
        // Truncation is legal only at the requested descriptor bound, never an arbitrary short packet.
        if (declared > data.size && data.size != 520) return null
        val ranges = ArrayList<ReadPerformanceRange>()
        for (offset in 8 until limit step 16) {
            val start = u32(data, offset)
            val beginSpeed = u32(data, offset + 4)
            val end = u32(data, offset + 8)
            val endSpeed = u32(data, offset + 12)
            if (start > end || beginSpeed == 0L || endSpeed == 0L ||
                beginSpeed >= 0xffffff00L || endSpeed >= 0xffffff00L) return null
            ranges.add(ReadPerformanceRange(start, end, beginSpeed, endSpeed))
        }
        return ranges
    }
}

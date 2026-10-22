// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** One exclusive worker; synchronous sink consumes each owned writer batch.
 * Failed/incomplete extraction must discard this object, never call finish.
 * No publication ownership or encoder configuration is changed here.
 */
class WriterPcmBatches(beginLba: Int, private val endLba: Int,
                       private val write: (ByteArray) -> Unit) {
    private var nextLba = beginLba
    private val pending = ByteArray(16 * 2352)
    private var used = 0
    private var finished = false

    init { require(beginLba >= 0 && endLba > beginLba) }

    fun append(beginLba: Int, pcm: ByteArray) {
        check(!finished)
        require(beginLba == nextLba && pcm.isNotEmpty() && pcm.size % 2352 == 0)
        val sectors = pcm.size / 2352
        require(beginLba.toLong() + sectors <= endLba.toLong())
        var offset = 0
        while (offset < pcm.size) {
            val count = minOf(pending.size - used, pcm.size - offset)
            pcm.copyInto(pending, used, offset, offset + count)
            used += count
            offset += count
            if (used == pending.size) {
                write(pending.copyOf())
                used = 0
            }
        }
        nextLba += sectors
    }

    fun finish() {
        check(!finished && nextLba == endLba)
        finished = true
        if (used > 0) write(pending.copyOf(used))
        used = 0
    }
}

package org.open2352.player.scsi

/** Low-level SCSI pass-through contract implemented by BotTransport. */
interface ScsiTransport {
    @Throws(ScsiException::class)
    fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray?

    @Throws(ScsiException::class)
    fun resetRecovery()

    /** Remaining logical-operation budget; legacy backends retain their compatibility entry. */
    @Throws(ScsiException::class)
    fun resetRecovery(timeoutMs: Int) {
        require(timeoutMs > 0)
        resetRecovery()
    }

    fun close()
}

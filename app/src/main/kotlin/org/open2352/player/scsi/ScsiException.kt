package org.open2352.player.scsi

/** USB failures are not target SCSI status or actionable sense. */
enum class ScsiFault { UNKNOWN, COMMAND, TRANSPORT, REMOVED, PROTOCOL, SHORT_DATA, RECOVERY, CANCELLED, DEADLINE }

/** Fixed transport locations only; never derived from arbitrary exception text. */
enum class TransportFailureStage { UNKNOWN, CBW, DATA_IN, DATA_OUT, CSW, RECOVERY_REQUIRED }

/** SCSI status and optional REQUEST SENSE bytes, retained without copying. */
open class ScsiException : Exception {
    @JvmField val status: Int
    @JvmField val sense: ByteArray?
    /** Legacy status is retained; BOT never exposes a target SCSI status byte. */
    @JvmField val botStatus: Int
    @JvmField val scsiStatus: Int

    @JvmField val fault: ScsiFault
    @JvmField var transportStage: TransportFailureStage = TransportFailureStage.UNKNOWN

    constructor(message: String?, fault: ScsiFault = ScsiFault.UNKNOWN) : this(message, -1, null, null, -1, -1, fault)
    constructor(message: String?, cause: Throwable?) : this(message, -1, null, cause)
    constructor(message: String?, status: Int, sense: ByteArray?) : this(message, status, sense, null)
    constructor(message: String?, status: Int, sense: ByteArray?, cause: Throwable?) :
        this(message, status, sense, cause, -1, status)

    constructor(message: String?, status: Int, sense: ByteArray?, cause: Throwable?, botStatus: Int, scsiStatus: Int,
                fault: ScsiFault = if (botStatus == 2) ScsiFault.PROTOCOL else if (sense != null || botStatus == 1) ScsiFault.COMMAND else ScsiFault.UNKNOWN) : super(message, cause) {
        this.fault = fault
        this.status = status
        this.sense = sense
        this.botStatus = botStatus
        this.scsiStatus = scsiStatus
    }

    enum class SessionInvalidation { REMOVED, MEDIA_REVALIDATION, DEVICE_REVALIDATION, UNKNOWN_UNIT_ATTENTION, UNCLASSIFIABLE_COMMAND }

    /** Invalidates evidence, not necessarily the physical medium or USB connection. */
    fun sessionInvalidation(): SessionInvalidation? = when {
        fault == ScsiFault.REMOVED -> SessionInvalidation.REMOVED
        fault != ScsiFault.COMMAND -> null
        senseKey() < 0 -> SessionInvalidation.UNCLASSIFIABLE_COMMAND
        senseKey() == 2 && asc() == 0x3A -> SessionInvalidation.MEDIA_REVALIDATION
        senseKey() != 6 -> null
        ascq() < 0 -> SessionInvalidation.UNKNOWN_UNIT_ATTENTION
        asc() == 0x28 -> SessionInvalidation.MEDIA_REVALIDATION
        asc() == 0x29 -> SessionInvalidation.DEVICE_REVALIDATION
        else -> SessionInvalidation.UNKNOWN_UNIT_ATTENTION
    }

    fun invalidatesMediaSession(): Boolean = sessionInvalidation() != null

    internal fun canAcknowledgeInitialization(): Boolean = fault == ScsiFault.COMMAND &&
        senseKey() == 6 && ascq() >= 0 && asc() in listOf(0x28, 0x29)

    /** Unknown or truncated headers must not manufacture actionable sense fields. */
    private fun responseCode(): Int = sense?.firstOrNull()?.toInt()?.and(0x7F) ?: -1

    private fun field(fixedOffset: Int, descriptorOffset: Int): Int {
        val bytes = sense ?: return -1
        if (bytes.size < 8) return -1
        val offset = when (responseCode()) {
            0x70, 0x71 -> fixedOffset
            0x72, 0x73 -> descriptorOffset
            else -> return -1
        }
        val declaredLength = 8 + (bytes[7].toInt() and 0xFF)
        if (responseCode() in listOf(0x72, 0x73) && declaredLength > bytes.size) return -1
        return if (offset < bytes.size && offset < declaredLength) bytes[offset].toInt() and 0xFF else -1
    }

    open fun senseKey(): Int {
        val key = field(2, 1)
        return if (key < 0) -1 else key and 0x0F
    }
    open fun asc(): Int = field(12, 2)
    open fun ascq(): Int = field(13, 3)
}

package org.open2352.player.scsi

import org.junit.Test
import org.junit.Assert.*
import java.lang.reflect.Modifier

class ScsiExceptionTest {
    @Test fun reviewUnclassifiableDescriptorCannotAuthorizeEstablishedSnapshotReuse() {
        val bytes = byteArrayOf(0x72, 6, 0x29, 0, 0, 0, 0, 4)
        val error = ScsiException("truncated descriptor", 2, bytes)
        assertEquals(-1, error.senseKey()); assertEquals(-1, error.asc()); assertEquals(-1, error.ascq())
        assertSame(bytes, error.sense); assertEquals(ScsiFault.COMMAND, error.fault)
        assertFalse(error.canAcknowledgeInitialization())
        assertTrue("Unclassifiable command sense must conservatively invalidate evidence", error.invalidatesMediaSession())
        assertNotEquals(ScsiException.SessionInvalidation.REMOVED, error.sessionInvalidation())
        assertNotEquals(ScsiException.SessionInvalidation.MEDIA_REVALIDATION, error.sessionInvalidation())
    }

    @Test fun unitAttentionReasonsInvalidateEvidenceWithoutInventingRemoval() {
        for ((asc, reason) in listOf(0x28 to ScsiException.SessionInvalidation.MEDIA_REVALIDATION,
            0x29 to ScsiException.SessionInvalidation.DEVICE_REVALIDATION,
            0x2a to ScsiException.SessionInvalidation.UNKNOWN_UNIT_ATTENTION)) {
            val error = ScsiException("ua", 2, byteArrayOf(0x72, 6, asc.toByte(), 0, 0, 0, 0, 0))
            assertEquals(reason, error.sessionInvalidation())
            assertTrue(error.invalidatesMediaSession())
            assertEquals(ScsiFault.COMMAND, error.fault)
            assertEquals(asc == 0x28 || asc == 0x29, error.canAcknowledgeInitialization())
        }
        val truncated = ScsiException("partial ua", 2,
            byteArrayOf(0x70, 0, 6, 0, 0, 0, 0, 6, 0, 0, 0, 0, 0x29))
        assertEquals(ScsiException.SessionInvalidation.UNKNOWN_UNIT_ATTENTION, truncated.sessionInvalidation())
        assertFalse(truncated.canAcknowledgeInitialization())
    }

    // Catches reading descriptor sense with fixed-format byte offsets.
    @Test fun descriptorSenseUsesItsHeaderFields() {
        val bytes = byteArrayOf(0x72, 0x05, 0x20, 0x01, 0, 0, 0, 0)
        val error = ScsiException("illegal request", 1, bytes)

        assertEquals(5, error.senseKey())
        assertEquals(0x20, error.asc())
        assertEquals(1, error.ascq())
        assertSame(bytes, error.sense)
    }

    // Catches treating bytes beyond fixed sense's declared length as valid ASC/ASCQ.
    @Test fun fixedSenseDoesNotReadFieldsOutsideDeclaredLength() {
        val bytes = byteArrayOf(0x70, 0, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x3a, 0x01)
        val error = ScsiException("truncated sense", 1, bytes)

        assertEquals(2, error.senseKey())
        assertEquals(-1, error.asc())
        assertEquals(-1, error.ascq())
    }

    // Catches interpreting unrelated or malformed data as a known sense format.
    @Test fun unsupportedSenseResponseCodeDoesNotInventSenseFields() {
        val bytes = byteArrayOf(0x74, 0, 0x05, 0, 0, 0, 0, 6, 0, 0, 0, 0, 0x20, 0x01)
        val error = ScsiException("unknown sense format", 1, bytes)

        assertEquals(-1, error.senseKey())
        assertEquals(-1, error.asc())
        assertEquals(-1, error.ascq())
    }

    @Test fun descriptorDeclaringMissingPayloadIsNotActionable() {
        val bytes = byteArrayOf(0x72, 5, 0x20, 0, 0, 0, 0, 4)
        val error = ScsiException("truncated descriptor", 1, bytes)
        assertEquals(-1, error.senseKey())
        assertEquals(-1, error.asc())
        assertEquals(-1, error.ascq())
        assertSame(bytes, error.sense)
    }

    @Test fun constructorsKeepNullMessageCauseAndSenseIdentity() {
        val a = ScsiException(null)
        assertNull(a.message); assertNull(a.cause); assertNull(a.sense); assertEquals(-1, a.status)
        val cause = Throwable("cause")
        val b = ScsiException(null, cause)
        assertSame(cause, b.cause); assertEquals(-1, b.status)
        val sense = ByteArray(14)
        val c = ScsiException("check", 255, sense)
        assertSame(sense, c.sense); assertNull(c.cause); assertEquals(255, c.status)
        val d = ScsiException(null, 2, sense, cause)
        assertSame(sense, d.sense); assertSame(cause, d.cause); assertNull(d.message)
        assertFalse(Modifier.isFinal(ScsiException::class.java.modifiers))
        assertTrue(Modifier.isFinal(ScsiException::class.java.getField("sense").modifiers))
    }
    @Test fun senseBytesRemainMutableUnsignedAndLengthGuarded() {
        for (n in 0..14) {
            val bytes = ByteArray(n) { 0xfe.toByte() }
            if (n > 0) bytes[0] = 0x70
            if (n > 7) bytes[7] = 6
            val e = ScsiException("sense", 2, bytes)
            assertEquals(if (n >= 8) 14 else -1, e.senseKey())
            assertEquals(if (n > 12) 254 else -1, e.asc())
            assertEquals(if (n > 13) 254 else -1, e.ascq())
        }
        val bytes = ByteArray(14)
        bytes[0] = 0x70
        bytes[7] = 6
        val e = ScsiException("x", 2, bytes)
        bytes[2] = 0x85.toByte(); bytes[12] = 0xff.toByte(); bytes[13] = 0x80.toByte()
        assertEquals(5, e.senseKey()); assertEquals(255, e.asc()); assertEquals(128, e.ascq())
    }
}

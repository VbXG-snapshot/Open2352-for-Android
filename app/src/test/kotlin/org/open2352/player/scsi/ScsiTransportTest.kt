package org.open2352.player.scsi

import org.junit.Test
import org.junit.Assert.*

class ScsiTransportTest {
    @Test fun remainingBudgetCompatibilityRejectsInvalidInputAndDelegatesOnce() {
        var resets = 0
        val failure = ScsiException("legacy reset")
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? = null
            override fun resetRecovery() { resets++; throw failure }
            override fun close() {}
        }
        for (timeout in intArrayOf(0, -1)) {
            try { transport.resetRecovery(timeout); fail("Invalid recovery budget accepted") }
            catch (_: IllegalArgumentException) { assertEquals(0, resets) }
        }
        try { transport.resetRecovery(7); fail("Legacy failure lost") }
        catch (actual: ScsiException) { assertSame(failure, actual); assertEquals(1, resets) }
    }

    @Test fun kotlinImplementationAcceptsNullArraysAndReturnsIdentityOrNull() {
        val payload = byteArrayOf(1, 2)
        val error = ScsiException(null)
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                assertNull(cdb); assertNull(dataOut); assertEquals(-3, timeoutMs)
                if (dataInLen < 0) throw error
                return if (dataInLen == 0) null else payload
            }
            override fun resetRecovery() { throw error }
            override fun close() {}
        }
        assertNull(transport.execute(null, null, 0, -3))
        assertSame(payload, transport.execute(null, null, 2, -3))
        try { transport.execute(null, null, -1, -3); fail() } catch (e: ScsiException) { assertSame(error, e) }
        try { transport.resetRecovery(); fail() } catch (e: ScsiException) { assertSame(error, e) }
        transport.close()
        val execute = ScsiTransport::class.java.getMethod("execute", ByteArray::class.java, ByteArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        assertArrayEquals(arrayOf(ScsiException::class.java), execute.exceptionTypes)
        assertArrayEquals(arrayOf(ScsiException::class.java), ScsiTransport::class.java.getMethod("resetRecovery").exceptionTypes)
        assertEquals(ByteArray::class.java, execute.returnType)
    }
}

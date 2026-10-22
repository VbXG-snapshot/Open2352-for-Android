package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.ScsiFault

/** Tests the future JNI callback's real single-command adapter, without loading a .so. */
class DriveReadBoundaryTest {
    private class SingleCommandDrive : Drive(null) {
        var calls = 0
        var timeout = 0
        var failure: ScsiException? = null
        var afterRead: () -> Unit = {}
        override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
            calls++
            timeout = timeoutMs
            failure?.let { throw it }
            afterRead()
            return ByteArray(sectors * 2352) { (it % 251).toByte() }
        }
    }

    private fun boundary(drive: Drive, current: () -> Long = { 7L }, now: () -> Long = { 100L }): Any {
        val type = try { Class.forName("org.open2352.player.rip.secure.DriveReadBoundary") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("Single-command deadline/identity boundary is not implemented", type)
        return type!!.constructors.single().newInstance(drive, 7L, current, now)
    }

    private fun read(boundary: Any, deadline: Long, maximum: Long, cancelled: Boolean = false): Any =
        boundary.javaClass.getMethod("readOnce", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(boundary, 10, 2, deadline, maximum, cancelled)!!

    private fun error(response: Any): String = response.javaClass.getMethod("getError").invoke(response)!!.toString()

    @Test fun nativeCallbackReportsBoundedScsiFailureWithoutRetryOrPcm() {
        val drive = SingleCommandDrive()
        drive.failure = ScsiException("private device identity", 1, byteArrayOf(
            0x70, 0, 5, 0, 0, 0, 0, 6, 0, 0, 0, 0, 0x24, 0), null, 1, 1, ScsiFault.COMMAND)
        val callbacks = NativeReadCallbacks(DriveReadBoundary(drive, 7, { 7 }, { 100 })) { false }
        val method = callbacks.javaClass.methods.firstOrNull { it.name == "setFailureListener" }
        assertNotNull("native read failure loses bounded SCSI provenance", method)
        var seen: BoundaryReadResult? = null
        var range = -1 to -1
        val listener: (Int, Int, BoundaryReadResult) -> Unit = { begin, count, result ->
            range = begin to count; seen = result
        }
        method!!.invoke(callbacks, listener)
        assertNull(callbacks.readOnce(17, 32, 137, 32L * 2352))
        assertEquals(17 to 32, range)
        assertEquals(ReadBoundaryError.PROTOCOL, seen!!.error)
        assertSame(drive.failure, seen!!.cause)
        assertEquals(1, drive.calls)
        assertEquals(6, callbacks.errorCode())
    }
    @Test fun remainingDeadlineAndAllocationCapAreEnforcedBeforeCommand() {
        val drive = SingleCommandDrive()
        val reader = boundary(drive)
        assertEquals("NONE", error(read(reader, 137, 4704)))
        assertEquals(37, drive.timeout)
        assertEquals(1, drive.calls)
        assertEquals("MEMORY_LIMIT", error(read(reader, 137, 4703)))
        assertEquals("DEADLINE", error(read(reader, 100, 4704)))
        assertEquals("CANCELLED", error(read(reader, 137, 4704, true)))
        assertEquals(1, drive.calls)
    }

    @Test fun identityChangedDuringCommandDiscardsPcmAndPreventsFurtherIo() {
        val drive = SingleCommandDrive()
        var generation = 7L
        val reader = boundary(drive, { generation })
        drive.afterRead = { generation = 8L }
        val response = read(reader, 137, 4704)
        assertEquals("STALE_IDENTITY", error(response))
        assertNull(response.javaClass.getMethod("getPcm").invoke(response))
        generation = 7L
        assertEquals("STALE_IDENTITY", error(read(reader, 137, 4704)))
        assertEquals(1, drive.calls)
    }

    @Test fun deviceFailureIsStructuredAndNeverHiddenRetried() {
        val drive = SingleCommandDrive()
        drive.failure = ScsiException("removed", fault = ScsiFault.REMOVED)
        val response = read(boundary(drive), 137, 4704)
        assertEquals("REMOVED", error(response))
        assertSame(drive.failure, response.javaClass.getMethod("getCause").invoke(response))
        assertEquals(1, drive.calls)
    }
}

package org.open2352.player.scsi

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Original literal fixtures; MMC-6 r02g 6.7.2/6.7.3.2, MMC-3 r10g 6.3.11. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DriveSpeedTest {
    private fun refusal(): ScsiException = ScsiException("unsupported", 2,
        byteArrayOf(0x70,0,5,0,0,0,0,6,0,0,0,0,0x20,0))

    @Test fun zeroReportsExplainNoReportAndSnapshotsDefensivelyCopyRanges() {
        val mode = byteArrayOf(0,22,0,0,0,0,0,0,0x2a,14,0,0,0,0,0,0,0,0,0,0,0,0,0,0)
        val emptyPerformance = byteArrayOf(0,0,0,4,0,0,0,0)
        val report = Drive(DriveTest.Script(mode, emptyPerformance), {0L}, {}).querySpeedSnapshot(10)
        assertEquals(SpeedUnknownReason.NO_REPORT, report.unknownReason)
        val source = arrayListOf(ReadPerformanceRange(0,256,1411,5644))
        val snapshot = DriveSpeedSnapshot(10, ranges = source)
        source.clear()
        assertEquals(1, snapshot.ranges.size)
        try { (snapshot.ranges as MutableList).clear(); fail("Snapshot collection mutable") }
        catch (_: UnsupportedOperationException) {}
    }

    @Test fun modeTenSkipsBlockDescriptorsAndUnrelatedSubpages() {
        val data = byteArrayOf(0,34,0,0,0,0,0,8,
            0,0,0,0,0,0,0,0, 0x41,1,0,0,
            0x2a,14,0,0,0,0,0,0,0x16,0x0c,0,0,0,0,5,0x83.toByte())
        assertEquals(Pair(5644L,1411L), DriveSpeedParser.mode(data,true))
        val failure = ScsiException("read error",2,byteArrayOf(0x72,3,0x11,0,0,0,0,0))
        val unknown = Drive(DriveTest.Script(failure,failure,failure),{0L},{}).querySpeedSnapshot(2)
        assertEquals(SpeedUnknownReason.QUERY_FAILED,unknown.unknownReason)
        assertTrue(Drive(DriveTest.Script(failure),{0L},{}).requestSpeed(8) is SpeedSetResult.Failed)
    }

    @Test fun fallbackSkipsSixByteHeaderAndBlockDescriptorsWithoutInventingSupport() {
        val mode6 = byteArrayOf(27,0,0,8, 0,0,0,0,0,0,0,0,
            0x2a,14,0,0,0,0,0,0,0x16,0x0c,0,0,0,0,5,0x83.toByte())
        val script = DriveTest.Script(refusal(), mode6, refusal())
        val snapshot = Drive(script, { 0L }, {}).querySpeedSnapshot(8)
        assertEquals(SpeedSource.MODE_SENSE_6, snapshot.modeSource)
        assertEquals(5644L, snapshot.maximumReadKbps)
        assertEquals(1411L, snapshot.currentReadKbps)
        assertTrue(snapshot.supportedReadKbps.isEmpty())
        script.command(1,255,5000,0x1a,8,0x2a,0,255,0)
    }
    @Test fun malformedLengthsAndWriteReportsNeverBecomeReadChoices() {
        val mode = byteArrayOf(0,22,0,0,0,0,0,0,0x2a,14,0,0,0,0,0,0,0x16,0x0c,0,0,0,0,5,0x83.toByte())
        for (length in 0 until mode.size) assertNull(DriveSpeedParser.mode(mode.copyOf(length),true))
        assertNull(DriveSpeedParser.mode(mode.clone().apply { this[7] = 127 },true))
        assertNull(DriveSpeedParser.mode(mode.clone().apply { this[9] = 127 },true))
        val read = byteArrayOf(0,0,0,20,0,0,0,0,0,0,0,0,0,0,5,0x83.toByte(),0,0,1,0,0,0,0x16,0x0c)
        for (length in 0 until read.size) assertNull(DriveSpeedParser.performance(read.copyOf(length)))
        assertNull(DriveSpeedParser.performance(read,3))
        assertNull(DriveSpeedParser.performance(read.clone().apply { this[4] = 2 }))
        assertNull(DriveSpeedParser.performance(read.clone().apply { this[0] = 0x7f }))
        assertEquals(listOf(ReadPerformanceRange(0,256,1411,5644)), DriveSpeedParser.performance(read))
    }
    @Test fun optionalUnsupportedDoesNotHideCancellationMediaOrProtocolTerminals() {
        val snapshot = Drive(DriveTest.Script(refusal(),refusal(),refusal()),{0L},{}).querySpeedSnapshot(3)
        assertEquals(SpeedUnknownReason.UNSUPPORTED,snapshot.unknownReason)
        assertTrue(snapshot.ranges.isEmpty())
        assertTrue(Drive(DriveTest.Script(refusal()),{0L},{}).requestSpeed(8) is SpeedSetResult.Unsupported)
        for (fault in listOf(ScsiFault.CANCELLED,ScsiFault.PROTOCOL,ScsiFault.RECOVERY,ScsiFault.REMOVED,
            ScsiFault.TRANSPORT,ScsiFault.DEADLINE,ScsiFault.UNKNOWN)) {
            val marker = ScsiException("terminal",fault=fault)
            for (query in listOf(true,false)) {
                val script = DriveTest.Script(marker)
                try {
                    val drive = Drive(script,{0L},{})
                    if (query) drive.querySpeedSnapshot(1) else drive.requestSpeed(0)
                    fail("Terminal fault was hidden")
                } catch (error: ScsiException) { assertSame(marker,error.cause) }
                assertEquals(1,script.commands.size)
            }
        }
    }
    @Test fun automaticRequestActuallyEncodesMaximumInsteadOfSkippingOrZero() {
        val script = DriveTest.Script(null)
        val method = Drive::class.java.methods.firstOrNull { it.name == "requestSpeed" }
        assertNotNull("Typed speed request API is missing", method)
        method!!.invoke(Drive(script, { 0L }, {}), 0)
        script.command(0, 0, 5000, 0xbb, 0, 255, 255, 0, 0, 0, 0, 0, 0, 0, 0)
    }
    @Test fun queryUsesBoundedNominalReadPerformanceNotWriteDescriptors() {
        val mode = byteArrayOf(0,22,0,0,0,0,0,0, 0x2a,14,0,0,0,0,0,0, 0x16,0x0c,0,0,0,0,5,0x83.toByte())
        val performance = byteArrayOf(0,0,0,20,0,0,0,0, 0,0,0,0,0,0,5,0x83.toByte(), 0,0,1,0,0,0,0x16,0x0c)
        val script = DriveTest.Script(mode, performance)
        val method = Drive::class.java.methods.firstOrNull { it.name == "querySpeedSnapshot" }
        assertNotNull("Worker speed query API is missing", method)
        val snapshot = method!!.invoke(Drive(script, { 0L }, {}), 7L)
        assertEquals(7L, snapshot.javaClass.getMethod("getGeneration").invoke(snapshot))
        assertEquals(5644L, snapshot.javaClass.getMethod("getMaximumReadKbps").invoke(snapshot))
        assertEquals(1411L, snapshot.javaClass.getMethod("getCurrentReadKbps").invoke(snapshot))
        script.command(0, 512, 5000, 0x5a,8,0x2a,0,0,0,0,2,0,0)
        script.command(1, 520, 5000, 0xac,0x10,0,0,0,0,0,0,0,32,0,0)
    }
}

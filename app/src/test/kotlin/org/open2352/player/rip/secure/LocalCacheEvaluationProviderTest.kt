// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.scsi.Drive
class LocalCacheEvaluationProviderTest {
    private fun wire() = longArrayOf(1,1,1,0,12,2,2,1,3,0,2,0,
        100,0,0,3,1,0, 100,0,0,9,2,0)
    @Test fun actualBoundaryCallbacksReadDriveOnceWithoutHiddenRetry() {
        var calls = 0
        val drive = object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                assertEquals(100, lba); assertEquals(1, sectors); assertTrue(timeoutMs in 1..1000)
                calls++; return ByteArray(2352)
            }
            override fun readCd(lba: Int, sectors: Int): ByteArray = error("hidden retry path")
        }
        var destroyed = 0
        val budget = NativeTaskBudget({ 77 }, {}, { destroyed++ })
        val provider = LocalCacheEvaluationProvider { handle, callbacks, identity, extents ->
            assertEquals(77, handle); assertArrayEquals(longArrayOf(0,0,0,7), identity)
            assertArrayEquals(intArrayOf(100,800,0), extents)
            repeat(2) { assertEquals(2352, callbacks.readOnce(100,1,System.nanoTime()/1_000_000L+1000,2352)!!.size) }
            wire()
        }
        val binding = provider.evaluate(CacheEvaluationRequest(drive,7,listOf(CacheProbeExtent(100,800,0)),budget,{7},{false}))
        assertEquals(2, calls)
        assertEquals(ProbeExecution.Completed, binding.localProbe!!.assessment.execution)
        assertEquals(CacheQualification.Unknown, binding.localProbe.assessment.qualification)
        assertNotNull(binding.preflight(7))
        assertEquals(0, binding.wireFor(7)[4])
        budget.workerFinished(); budget.workerFinished(); assertEquals(1, destroyed)
    }
    private fun dispatched(callbacks: NativeReadCallbacks): Boolean =
        callbacks.javaClass.getMethod("readDispatched").invoke(callbacks) as Boolean
    @Test fun generationAndCancellationRecheckedImmediatelyBeforeDeviceDispatch() {
        var calls=0
        val drive=object : Drive(null) {
            override fun readCdOnce(lba: Int,sectors: Int,timeoutMs: Int): ByteArray { calls++; return ByteArray(2352) }
        }
        var generations=0
        val stale=NativeReadCallbacks(DriveReadBoundary(drive,7,{ if (++generations==1) 7 else 8 },{100})) {false}
        assertNull(stale.readOnce(100,1,200,2352))
        assertEquals(17,stale.errorCode()); assertFalse(dispatched(stale)); assertEquals(0,calls)
        var cancellations=0
        val cancelled=NativeReadCallbacks(DriveReadBoundary(drive,7,{7},{100})) { ++cancellations>1 }
        assertNull(cancelled.readOnce(100,1,200,2352))
        assertEquals(12,cancelled.errorCode()); assertFalse(dispatched(cancelled)); assertEquals(0,calls)
    }
    @Test fun successfulAndThrownDeviceCallsBothReportDispatchAndResetNextCall() {
        var failure=false
        val drive=object : Drive(null) {
            override fun readCdOnce(lba: Int,sectors: Int,timeoutMs: Int): ByteArray {
                if (failure) throw org.open2352.player.scsi.ScsiException("transport",fault=org.open2352.player.scsi.ScsiFault.TRANSPORT)
                return ByteArray(2352)
            }
        }
        val callbacks=NativeReadCallbacks(DriveReadBoundary(drive,7,{7},{100})) {false}
        assertNotNull(callbacks.readOnce(100,1,200,2352)); assertTrue(dispatched(callbacks))
        failure=true
        assertNull(callbacks.readOnce(100,1,200,2352)); assertTrue(dispatched(callbacks)); assertEquals(5,callbacks.errorCode())
        assertNull(callbacks.readOnce(100,1,100,2352)); assertFalse(dispatched(callbacks)); assertEquals(13,callbacks.errorCode())
    }
    @Test fun lateTransportFailureIsNotDowngradedToProbeDeadline() {
        var now = 100L
        val drive = object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                now = 1000L
                throw org.open2352.player.scsi.ScsiException("transport", fault = org.open2352.player.scsi.ScsiFault.TRANSPORT)
            }
        }
        val result = DriveReadBoundary(drive, 7, { 7 }, { now }).readOnce(100,1,200,2352,false)
        assertEquals(ReadBoundaryError.TRANSPORT, result.error)
        assertNull(result.pcm)
    }
    @Test fun diagnosedPositionsRemainBoundedAndUnknown() {
        val w = wire().copyOf(26); w[7]=0; w[11]=1; w[24]=100; w[25]=0
        val result = LocalCacheEvaluationProvider.decode(w,longArrayOf(0,0,0,7))
        assertEquals(listOf(CacheProbeDiscrepancy(100,0)), result.discrepancies)
        assertFalse(result.assessment.qualifiedFor(CacheSessionIdentity(0,0,0,7)))
        assertEquals(2, result.samples.size)
    }
    @Test fun invalidVersionCountsAndFakeQualificationRejected() {
        for (index in listOf(0,9,10,11)) {
            val w=wire(); w[index]=99
            try { LocalCacheEvaluationProvider.decode(w,longArrayOf(0,0,0,7)); fail("malformed wire accepted") }
            catch (_: IllegalArgumentException) {}
        }
    }
    @Test fun cancelBeforeInstallationSignalsAndDestroyOccursAfterWorker() {
        val events=mutableListOf<String>()
        val budget=NativeTaskBudget({ events.add("create"); 9 }, {events.add("cancel")}, {events.add("destroy")})
        budget.cancel(); assertTrue(events.isEmpty())
        assertEquals(9, budget.handle()); assertEquals(9, budget.handle())
        assertEquals(listOf("create","cancel"),events)
        budget.workerFinished(); assertEquals(listOf("create","cancel","destroy"),events)
    }
    @Test fun fatalProbeErrorsCannotBeTreatedAsUnknownCacheOnly() {
        for (termination in listOf(5L,6L,8L,10L,11L,12L,17L,18L)) {
            val w=wire(); w[1]=3; w[3]=termination
            val result=LocalCacheEvaluationProvider.decode(w,longArrayOf(0,0,0,7))
            val binding=CacheEvaluationBinding(longArrayOf(0,0,0,7),CacheEvaluationSnapshot(LongArray(8)),result)
            assertEquals(termination.toInt(),binding.preflight(7)!!.termination)
        }
    }
}

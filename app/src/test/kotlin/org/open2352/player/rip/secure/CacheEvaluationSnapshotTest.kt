package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class CacheEvaluationSnapshotTest {
    @Test fun fatalProbeFailureIsDeviceFailureNotUnknownCache() {
        val probe = LocalCacheProbeResult(CacheAssessment(execution = ProbeExecution.Failed,
            methodVersion = 1, termination = 6), emptyList(), emptyList(), null)
        val binding = CacheEvaluationBinding(longArrayOf(0, 0, 0, 7),
            CacheEvaluationSnapshot(LongArray(8)), probe)
        val report = binding.preflight(7, PublicationPolicy.AllowLocalConsistency)!!
        assertEquals(6, report.termination)
        assertEquals(6, report.reason) // native DeviceFailure, not CacheIndependenceUnknown=1
        assertFalse(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
    }
    @Test fun missingStaleOrMalformedRecordsCannotQualify() {
        val type = try { Class.forName("org.open2352.player.rip.secure.CacheEvaluationSnapshot") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("App has no immutable evaluated-cache transport", type)
        val constructor = type!!.getConstructor(LongArray::class.java)
        val method = type.getMethod("wireFor", LongArray::class.java)
        val identity = longArrayOf(11, 22, 33, 7)
        fun result(wire: LongArray) = method.invoke(constructor.newInstance(wire), identity) as LongArray
        assertEquals(0, result(longArrayOf(11,22,33,7,0,0,0,0))[4])
        assertEquals(0, result(longArrayOf(11,22,33,6,2,99,0,0))[4])
        assertEquals(0, result(longArrayOf(11,22,34,7,2,99,0,0))[4])
        assertEquals(0, result(longArrayOf(11,22,33,7,2,0,0,0))[4])
        assertEquals(0, result(longArrayOf(11,22,33,7,3,99,4096,1))[4])
        assertEquals(0, result(longArrayOf(11,22,33,7,2,99,-1,0))[4])
        assertEquals(0, result(longArrayOf(11,22,33,7,99,99,0,0))[4])
        assertEquals(0, result(longArrayOf(11))[4])
        val valid = longArrayOf(11,22,33,7,2,99,0,0)
        val snapshot = constructor.newInstance(valid)
        valid[4] = 0
        assertArrayEquals(longArrayOf(11,22,33,7,2,99,0,0), method.invoke(snapshot, identity) as LongArray)
        assertEquals(3, result(longArrayOf(11,22,33,7,3,99,256,16))[4])
    }
}

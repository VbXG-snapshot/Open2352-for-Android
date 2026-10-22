package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.scsi.Drive

class PlaybackCallbackTest {
    @Test fun sharedCallbackContractMatchesRequiredJvmSignaturesWithoutLoadingJni() {
        val required = listOf(
            Triple("setReadPhase", listOf(Int::class.javaPrimitiveType!!), Void.TYPE),
            Triple("readOnce", listOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!), ByteArray::class.java),
            Triple("errorCode", emptyList(), Int::class.javaPrimitiveType!!),
            Triple("append", listOf(Int::class.javaPrimitiveType!!, ByteArray::class.java), Void.TYPE)
        )
        assertTrue(NativeCallbackContract::class.java.isAssignableFrom(NativeReadCallbacks::class.java))
        for ((name, parameters, result) in required) {
            assertEquals(result, NativeCallbackContract::class.java.getMethod(name, *parameters.toTypedArray()).returnType)
            assertEquals(result, NativeReadCallbacks::class.java.getMethod(name, *parameters.toTypedArray()).returnType)
        }
    }

    @Test fun reviewExtractionReadProgressIsBoundedAndRejectsStaleGeneration() {
        var generation = 1L
        var now = 10L
        val observed = mutableListOf<String>()
        val boundary = DriveReadBoundary(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int) = ByteArray(sectors * 2352)
        }, 1, { generation }, { now })
        val output = WriterPcmBatches(10, 42) {}
        val method = NativeReadCallbacks::class.java.methods.firstOrNull { it.name == "setProgressListener" }
        assertNotNull("Native callback adapter lacks progress/recovery events", method)
        val callbacks = NativeReadCallbacks(boundary, output) { false }
        val listener: (Int, Boolean) -> Unit = { position, recovery -> observed.add("$position:$recovery") }
        method!!.invoke(callbacks, listener)
        callbacks.readOnce(10, 16, 1000, 16L * 2352)
        callbacks.readOnce(10, 16, 1000, 16L * 2352)
        now = 300
        callbacks.readOnce(10, 16, 1000, 16L * 2352)
        generation = 2
        now = 600
        callbacks.readOnce(26, 16, 1000, 16L * 2352)
        assertEquals("Ordinary validation reread is not recovery", listOf("26:false", "26:false"), observed)
    }

    @Test fun explicitSuspectRecoveryPhaseIsNotInferredFromLbaDirection() {
        var now = 10L
        val observed = mutableListOf<Boolean>()
        val callbacks = NativeReadCallbacks(DriveReadBoundary(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int) = ByteArray(sectors * 2352)
        }, 1, { 1 }, { now }), WriterPcmBatches(10, 42) {}) { false }
        callbacks.setProgressListener { _, recovering -> observed.add(recovering) }
        val phase = NativeReadCallbacks::class.java.methods.firstOrNull { it.name == "setReadPhase" }
        assertNotNull("JNI must convey actual validation/recovery phase", phase)
        phase!!.invoke(callbacks, 0)
        callbacks.readOnce(10, 1, 1000, 2352)
        now = 300
        phase.invoke(callbacks, 1)
        callbacks.readOnce(10, 1, 1000, 2352)
        now = 600
        phase.invoke(callbacks, 2)
        callbacks.readOnce(26, 1, 1000, 2352)
        assertEquals(listOf(false, false, true), observed)
    }

    @Test fun mediumFailureReportsActualCauseWithoutBackwardReadHeuristic() {
        val observed = mutableListOf<Boolean>()
        val callbacks = NativeReadCallbacks(DriveReadBoundary(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray =
                throw org.open2352.player.scsi.ScsiException("medium", 2, ByteArray(18).also { it[0] = 0x70; it[2] = 3; it[7] = 10 })
        }, 1, { 1 }, { 10 }), WriterPcmBatches(10, 42) {}) { false }
        callbacks.setProgressListener { _, recovering -> observed.add(recovering) }
        callbacks.readOnce(10, 1, 1000, 2352)
        assertEquals(7, callbacks.errorCode())
        assertEquals(listOf(true), observed)
    }

    @Test fun playbackReadCallbacksDoNotRequireAnExtractionWriter() {
        val boundary = DriveReadBoundary(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray = ByteArray(sectors * 2352) { 42 }
        }, 1, { 1 }, { 10 })
        val constructor = NativeReadCallbacks::class.java.constructors.firstOrNull { it.parameterTypes.size == 2 }
        assertNotNull("Playback callbacks require an invalid empty extraction batch", constructor)
        val callbacks = constructor!!.newInstance(boundary, { false }) as NativeReadCallbacks
        assertArrayEquals(ByteArray(2352) { 42 }, callbacks.readOnce(10, 1, 100, 2352))
        assertEquals(0, callbacks.errorCode())
        try { callbacks.append(10, ByteArray(2352)); fail("Playback accepted extraction sink") }
        catch (_: IllegalStateException) {}
    }
}

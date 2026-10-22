package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.scsi.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [NativePlaybackReaderTest.UnloadedNative::class])
class NativePlaybackReaderTest {
    @Implements(NativeBridge::class)
    class UnloadedNative {
        companion object {
            var metadata = longArrayOf(0, 0, 0)
            @JvmStatic @Implementation fun __staticInitializer__() {
                val ctor = NativeBridge::class.java.getDeclaredConstructor().apply { isAccessible = true }
                org.robolectric.util.ReflectionHelpers.setStaticField(NativeBridge::class.java, "INSTANCE", ctor.newInstance())
            }
            @JvmStatic @Implementation fun createPlayback(begin: Int, end: Int, generation: Long): Long = 1
            @JvmStatic @Implementation fun readPlayback(handle: Long, callbacks: Any, begin: Int,
                sectors: Int, queued: Int, exhaustion: Long): Array<Any> = arrayOf(metadata, ByteArray(sectors * 2352))
            @JvmStatic @Implementation fun resetPlayback(handle: Long) {}
            @JvmStatic @Implementation fun destroy(handle: Long) {}
        }
    }

    private fun toc(): Toc = Toc.parse(ByteArray(20).also {
        it[1] = 18; it[2] = 1; it[3] = 1; it[6] = 1
        it[14] = 0xaa.toByte(); it[19] = 100
    })

    @Test fun unfinishedTransactionQuarantinesCleanupAndPreservesOriginalCause() {
        for (cancelled in listOf(false, true)) {
            val original = ScsiException("original partial READ CD",
                fault = if (cancelled) ScsiFault.CANCELLED else ScsiFault.DEADLINE).apply {
                transportStage = TransportFailureStage.DATA_IN
            }
            var resets = 0
            val drive = object : Drive(null) {
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray = throw original
                override fun recoverPlaybackTransport(timeoutMs: Int) { resets++ }
            }
            val reader = NativePlaybackReader(drive, toc(), 1, { 1 })
            val field = NativePlaybackReader::class.java.getDeclaredField("callbacks").apply { isAccessible = true }
            val callbacks = field.get(reader) as NativeReadCallbacks
            assertNull(callbacks.readOnce(0, 1, System.nanoTime() / 1_000_000 + 5000, 2352))
            if (cancelled) reader.cancel()
            try {
                reader.workerFinished()
                fail("Unfinished USB transaction must quarantine, including cancellation")
            } catch (failure: ScsiException) {
                assertEquals(ScsiFault.RECOVERY, failure.fault)
                assertSame(original, failure.cause)
            }
            assertEquals("Control acknowledgements must not advertise usable transport", 0, resets)
        }
    }

    @Test fun appendedPositionMetadataIsStickyAndLegacyCompatible() {
        val reader = NativePlaybackReader(object : Drive(null) {}, toc(), 1, { 1 })
        val status = { reader.javaClass.getMethod("getPositionUnverified").invoke(reader) as Boolean }
        UnloadedNative.metadata = longArrayOf(0, 0, 0)
        reader.read(0, 1, 75, 5100)
        assertFalse(status())
        UnloadedNative.metadata = longArrayOf(0, 1, 0, 1)
        reader.read(1, 1, 75, 5100)
        assertTrue(status())
        UnloadedNative.metadata = longArrayOf(0, 0, 0, 0)
        reader.read(2, 1, 75, 5100)
        assertTrue(status())
        reader.reset()
        assertFalse(status())
        reader.read(3, 1, 75, 5100)
        assertFalse(status())
        reader.workerFinished()
    }

    @Test fun cleanTransportCleanupDoesNotReset() {
        val reader = NativePlaybackReader(object : Drive(null) {
            override fun recoverPlaybackTransport(timeoutMs: Int) { fail("Clean transport was reset") }
        }, toc(), 1, { 1 })
        reader.workerFinished()
    }
}

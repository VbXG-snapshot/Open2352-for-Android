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
            var omittedBytes = 0
            @JvmStatic @Implementation fun __staticInitializer__() {
                val ctor = NativeBridge::class.java.getDeclaredConstructor().apply { isAccessible = true }
                org.robolectric.util.ReflectionHelpers.setStaticField(NativeBridge::class.java, "INSTANCE", ctor.newInstance())
            }
            @JvmStatic @Implementation fun createPlayback(begin: Int, end: Int, generation: Long): Long = 1
            @JvmStatic @Implementation fun readPlayback(handle: Long, callbacks: Any, begin: Int,
                sectors: Int, queued: Int, exhaustion: Long): Array<Any> = arrayOf(metadata, ByteArray(sectors * 2352 - omittedBytes))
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

    @Test fun reportedTailShortfallIsAcceptedOnlyAtAudioRangeEndAndWithinCap() {
        // toc(): one audio track 0..100.
        fun attempt(lba: Int, sectors: Int, frames: Long, omitted: Int): ByteArray? {
            val reader = NativePlaybackReader(object : Drive(null) {}, toc(), 1, { 1 })
            UnloadedNative.metadata = longArrayOf(0, 0, 0, 0, frames)
            UnloadedNative.omittedBytes = omitted
            return try { reader.read(lba, sectors, 75, 5100) } catch (_: ScsiException) { null }
            finally { UnloadedNative.omittedBytes = 0; UnloadedNative.metadata = longArrayOf(0, 0, 0) }
        }
        assertEquals(16 * 2352 - 120, attempt(84, 16, 30, 120)?.size)
        assertEquals(16 * 2352 - 588 * 4, attempt(84, 16, 588, 588 * 4)?.size)
        assertNull("shortfall above cap", attempt(84, 16, 589, 589 * 4))
        assertNull("shortfall before range end", attempt(68, 16, 30, 120))
        assertNull("length disagrees with reported shortfall", attempt(84, 16, 30, 124))
        assertNull("unreported short response", attempt(84, 16, 0, 120))
    }

    @Test fun cleanTransportCleanupDoesNotReset() {
        val reader = NativePlaybackReader(object : Drive(null) {
            override fun recoverPlaybackTransport(timeoutMs: Int) { fail("Clean transport was reset") }
        }, toc(), 1, { 1 })
        reader.workerFinished()
    }
}

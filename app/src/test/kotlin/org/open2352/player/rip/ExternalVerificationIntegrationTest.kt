// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip

import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.secure.*
import org.open2352.player.scsi.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExternalVerificationIntegrationTest {
    @Test fun publishedLocalTrackInvokesOfflineDefaultWithoutChangingLocalEvidence() = runTrack(false, false)
    @Test fun strictRejectedTrackNeverRunsPostPublicationVerifier() = runTrack(true, false)
    @Test fun cancelledTrackNeverRunsPostPublicationVerifier() = runTrack(false, true)

    private fun runTrack(strict: Boolean, cancel: Boolean) {
        val directory = Files.createTempDirectory("external-offline").toFile()
        val events = mutableListOf<String>()
        var external: Any? = null
        var quality: TrackQualityReport? = null
        var job: RipJobResult? = null
        val listener = Proxy.newProxyInstance(RipEngine.Listener::class.java.classLoader,
            arrayOf(RipEngine.Listener::class.java)) { _, method, args ->
            when (method.name) {
                "onTrackExternalVerification" -> { external = args!![1]; events.add("external") }
                "onTrackQuality" -> quality = args!![1] as TrackQualityReport
                "onJobResult" -> job = args!![0] as RipJobResult
                "onTrackDone" -> { assertEquals(!strict && !cancel, args!![2]); events.add(if (args[2] == true) "published" else "rejected") }
                "onTerminated" -> events.add("terminated")
            }
            null
        } as RipEngine.Listener
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
            override fun readCd(lba: Int, sectors: Int): ByteArray = error("No raw fallback")
        }, toc, null, directory, listener)
        val local = TrackQualityReport(5, 0, 3, 1, -1, true,
            AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations, 10, 26))
        if (strict) engine.setPublicationPolicy(PublicationPolicy.RequireQualifiedCache)
        engine.setSecurePreflight { null }
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            override fun cancel() {}
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                output.append(begin, ByteArray((end - begin) * 2352))
                output.finish()
                if (cancel) engine.cancel()
                return local
            }
        } }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (strict || cancel) {
                assertNull("Unpublished tracks must not run post-publication verification", external)
                assertTrue(job!!.audioErrors.correctedLbas.isEmpty())
                assertTrue(directory.listFiles()!!.isEmpty())
                assertFalse(events.contains("published"))
                assertTrue(events.contains("terminated"))
                return
            }
            assertNotNull("Published track must invoke and report the offline external verifier", external)
            assertEquals("NotPerformed", external!!.javaClass.simpleName)
            assertSame(local, quality)
            assertEquals(BitPerfect.UNVERIFIED, quality!!.bitPerfect)
            assertEquals(ExternalVerificationStatus.NOT_PERFORMED, quality!!.externalVerification)
            assertTrue(quality!!.mayPublish(PublicationPolicy.AllowLocalConsistency))
            assertFalse(quality!!.mayPublish(PublicationPolicy.RequireQualifiedCache))
            assertEquals(setOf(10), job!!.audioErrors.correctedLbas)
            assertEquals(listOf("external", "published", "terminated"), events)
            assertEquals(1, directory.listFiles()!!.size)
        } finally { directory.deleteRecursively() }
    }
}

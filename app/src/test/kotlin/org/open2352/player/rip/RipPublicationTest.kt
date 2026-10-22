package org.open2352.player.rip

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.File
import java.io.IOException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [29], shadows = [RipPublicationTest.Stream::class])
class RipPublicationTest {
    @get:Rule val temp = TemporaryFolder()
    private class Store : AudioPublication {
        val events = arrayListOf<String>()
        var copied = byteArrayOf()
        var duringCopy: (() -> Unit)? = null
        var duringCommit: (() -> Unit)? = null
        var failure: String? = null
        override fun insert(name: String, mime: String, relativePath: String): Uri {
            events.add("insert:$name:$mime:$relativePath")
            return Uri.parse("content://media/audio/42")
        }
        override fun copy(source: File, uri: Uri, cancelled: () -> Boolean) {
            events.add("copy"); copied = source.readBytes(); duringCopy?.invoke()
            if (failure == "copy" || failure == "close") throw IOException(failure)
            events.add("closed")
        }
        override fun commit(uri: Uri) { events.add("commit"); duringCommit?.invoke(); if (failure == "commit") throw IOException("commit") }
        override fun delete(uri: Uri) { events.add("delete"); if (failure == "delete") throw IOException("delete") }
    }
    private fun job(store: Store): RipOutputJob = RipOutputJob("Album", temp.newFolder(), null, store)
    @Test fun actualMediaStoreValuesCloseFailureAndUnpendingFailureCleanOnlyOwnedEntry() {
        val (media, _) = StorageProviderFixture.register()
        val resolver = org.robolectric.RuntimeEnvironment.getApplication().contentResolver
        val publication = MediaStorePublication(resolver)
        val source = temp.newFile("real.wav").apply { writeBytes(byteArrayOf(1,2,3)) }
        val uri = publication.insert("real.wav", "audio/wav", "Music/Open2352/Real/")
        val values = media.entries[uri]!!
        assertEquals(1, values.getAsInteger("is_pending")); assertEquals("audio/wav", values.getAsString("mime_type"))
        assertEquals("Music/Open2352/Real/", values.getAsString("relative_path"))
        Stream.stream = object : java.io.ByteArrayOutputStream() { override fun close() { throw IOException("close") } }
        try { publication.copy(source, uri) { false }; fail() } catch (expected: IOException) { assertEquals("close", expected.message) }
        assertEquals(1, values.getAsInteger("is_pending")); publication.delete(uri)
        assertEquals(listOf(uri), media.deleted)
        val committed = publication.insert("ok.wav", "audio/wav", "Music/Open2352/Real/")
        val out = object : java.io.ByteArrayOutputStream() { var closed = false; override fun close() { closed = true } }
        Stream.stream = out
        publication.copy(source, committed) { false }; assertTrue(out.closed)
        assertArrayEquals(byteArrayOf(1,2,3), out.toByteArray()); publication.commit(committed)
        assertEquals(0, media.entries[committed]!!.getAsInteger("is_pending"))
        try { publication.commit(android.net.Uri.parse("content://media/audio/missing")); fail() } catch (expected: IOException) {}
    }

    @org.robolectric.annotation.Implements(android.content.ContentResolver::class)
    class Stream : org.robolectric.shadows.ShadowContentResolver() {
        @org.robolectric.annotation.Implementation override fun openOutputStream(uri: Uri, mode: String): java.io.OutputStream? = stream
        companion object { var stream: java.io.OutputStream? = null }
    }

    @Test fun realProviderCloseAndCommitRejectionNeverPublishAndCleanStaging() {
        val (media, _) = StorageProviderFixture.register()
        for (closeFails in listOf(true, false)) {
            val resolver = org.robolectric.RuntimeEnvironment.getApplication().contentResolver
            val job = RipOutputJob("Provider failure", temp.newFolder(), null, MediaStorePublication(resolver))
            val source = job.trackFile("song.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            Stream.stream = object : java.io.ByteArrayOutputStream() {
                override fun close() { if (closeFails) throw IOException("close") }
            }
            media.rejectCommit = !closeFails
            try { job.publish(source, RipCommitGate()); fail("must not publish") } catch (expected: IOException) {}
            assertEquals(if (closeFails) 1 else 2, media.deleted.size)
            assertTrue(media.entries.isEmpty())
            job.close()
            assertFalse(source.exists()); assertFalse(job.stagingDirectory.exists())
        }
    }

    @Test fun actualCopyCancellationClosesOutputAndDeletesOnlyUncommittedEntry() {
        val (media, _) = StorageProviderFixture.register()
        val resolver = org.robolectric.RuntimeEnvironment.getApplication().contentResolver
        val gate = RipCommitGate()
        var closed = false
        Stream.stream = object : java.io.ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                super.write(bytes, offset, length); gate.cancel()
            }
            override fun close() { closed = true }
        }
        val job = RipOutputJob("Actual cancel", temp.newFolder(), null, MediaStorePublication(resolver))
        val source = job.trackFile("song.wav").apply { writeBytes(ByteArray(70000)) }
        try { job.publish(source, gate); fail() } catch (expected: RipCancelledException) {}
        assertTrue(closed); assertEquals(1, media.deleted.size); assertTrue(media.entries.isEmpty())
        assertFalse(source.exists()); job.close(); assertFalse(job.stagingDirectory.exists())
    }

    @Test fun failedDeletionRetainsOwnedJournalUntilRecoveryRetry() {
        val store = Store().apply { failure = "delete" }
        val job = job(store)
        val gate = RipCommitGate()
        store.duringCopy = { gate.cancel() }
        val source = job.trackFile("song.wav").apply { writeText("bytes") }
        try { job.publish(source, gate); fail() } catch (expected: IOException) {}
        assertEquals("content://media/audio/42", File(job.stagingDirectory, ".pending").readText())
        assertFalse(source.exists())
        store.failure = null
        job.close()
        assertFalse(job.stagingDirectory.exists())
    }

    @Test fun commitHoldingDecisionLockWinsAgainstConcurrentCancel() {
        val store = Store(); val job = job(store); val gate = RipCommitGate()
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        store.duringCommit = { entered.countDown(); assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        val file = job.trackFile("song.wav"); file.writeText("bytes")
        var result: RipTrackOutput? = null
        val publishing = Thread { result = job.publish(file, gate) }; publishing.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val cancelling = Thread { gate.cancel() }; cancelling.start()
        release.countDown(); publishing.join(5000); cancelling.join(5000)
        assertFalse(publishing.isAlive); assertFalse(cancelling.isAlive)
        assertNotNull(result); assertTrue(gate.isCancelled()); assertFalse(store.events.contains("delete"))
        job.close()
    }

    @Test fun onlyClosedCopyAndUnpendingProduceFinalUriAndNoStagingFile() {
        val store = Store(); val job = job(store); val file = job.trackFile("01 Song.wav"); file.writeBytes(byteArrayOf(1,2,3))
        val result = job.publish(file, RipCommitGate())!!
        assertEquals(Uri.parse("content://media/audio/42"), result.uri); assertNull(result.legacyFile)
        assertEquals("Music/Open2352/Album/", result.displayLocation)
        assertEquals(listOf("insert:01 Song.wav:audio/wav:Music/Open2352/Album/", "copy", "closed", "commit"), store.events)
        assertArrayEquals(byteArrayOf(1,2,3), store.copied); assertFalse(file.exists())
    }
    @Test fun cancellationBeforeAndDuringCopyRemovesUncommittedOnly() {
        for (before in listOf(true, false)) {
            val store = Store(); val job = job(store); val gate = RipCommitGate(); val file = job.trackFile("song.flac"); file.writeText("bytes")
            if (before) gate.cancel() else store.duringCopy = { gate.cancel() }
            assertNull(job.publish(file, gate)); assertFalse(file.exists()); assertFalse(store.events.contains("commit"))
            assertEquals(if (before) 0 else 1, store.events.count { it == "delete" })
        }
    }
    @Test fun cancellationAfterCommitRetainsPublishedAndStopsFurtherWork() {
        val store = Store(); val job = job(store); val gate = RipCommitGate(); val file = job.trackFile("song.flac"); file.writeText("bytes")
        val result = job.publish(file, gate); gate.cancel(); job.close()
        assertNotNull(result); assertTrue(gate.isCancelled()); assertFalse(store.events.contains("delete")); assertFalse(file.exists())
    }
    @Test fun copyCloseAndCommitFailuresNeverReturnSuccessAndDeletePending() {
        for (failure in listOf("copy", "close", "commit")) {
            val store = Store(); store.failure = failure; val job = job(store); val file = job.trackFile("song.wav"); file.writeText("bytes")
            try { job.publish(file, RipCommitGate()); fail("$failure must fail") } catch (expected: IOException) {}
            job.close(); assertEquals(1, store.events.count { it == "delete" }); assertFalse(file.exists())
        }
    }
}

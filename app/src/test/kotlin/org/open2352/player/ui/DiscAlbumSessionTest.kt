package org.open2352.player.ui

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.album.DiscAlbumSession

class DiscAlbumSessionTest {
    @Test fun nullTocDoesNotQueryOrConsumeMetadataRequest() {
        val session = DiscAlbumSession()
        val queries = Queries()
        session.onTrackList(null)
        session.requestMetadata(null, queries) { fail("No metadata for removed disc") }
        assertTrue(queries.tocs.isEmpty())
        val inserted = toc()
        session.onTrackList(inserted)
        session.requestMetadata(inserted, queries) {}
        assertEquals(listOf(inserted), queries.tocs)
    }

    @Test fun refreshRejectsConcurrentRequestsAndMergesOnlyUntouchedNonemptyFields() {
        val s = DiscAlbumSession(); val disc = toc(); s.onTrackList(disc)
        val q = Queries(); s.requestMetadata(disc, q) {}
        q.results[0](AlbumMeta.empty(disc).also { it.album = "Old"; it.year = "1999" })
        s.updateAlbum("Manual", "1999", "", "Unknown Artist", "", "", "", null)
        s.refreshMetadata(q) {}
        s.refreshMetadata(q) {}
        assertEquals(2, q.results.size); assertTrue(s.metadataLoading)
        q.results[1](AlbumMeta().also { it.album = "Remote"; it.year = "2026" })
        assertEquals("Manual", s.meta!!.album); assertEquals("2026", s.meta!!.year)
        assertFalse(s.metadataLoading)
        s.refreshMetadata(q) {}; q.results[2](null)
        assertEquals("Manual", s.meta!!.album); assertEquals("2026", s.meta!!.year)
    }

    @Test fun duplicateAndSupersededCallbacksCannotReplaceCompletedRequest() {
        val s = DiscAlbumSession(); val disc = toc(); s.onTrackList(disc)
        val q = Queries(); s.requestMetadata(disc, q) {}
        q.results[0](AlbumMeta().also { it.album = "First" })
        q.results[0](AlbumMeta().also { it.album = "Duplicate" })
        assertEquals("First", s.albumName())
        s.refreshMetadata(q) {}
        q.results[0](AlbumMeta().also { it.album = "Stale" })
        assertTrue(s.metadataLoading)
        q.results[1](AlbumMeta().also { it.album = "Second" })
        assertEquals("Second", s.albumName())
    }
    @Test fun trackEditsBeforeInitialLookupSurviveLateResult() {
        val s = DiscAlbumSession(); val disc = toc(); s.onTrackList(disc)
        val q = Queries(); s.requestMetadata(disc, q) {}
        s.updateTrack(0, 1, "My title", "My artist")
        q.results[0](AlbumMeta.empty(disc).also { it.trackTitles[0] = "Remote" })
        assertEquals("My title", s.meta!!.trackTitles[0])
        assertEquals("My artist", s.trackArtist(0))
    }
    private fun toc(): Toc = MainActivityFixture.disc()
    private class Queries : DiscAlbumSession.Lookup {
        val results = mutableListOf<(AlbumMeta?) -> Unit>()
        val tocs = mutableListOf<Toc?>()
        override fun lookup(toc: Toc?, result: (AlbumMeta?) -> Unit) {
            tocs.add(toc)
            results.add(result)
        }
    }
    @Test fun identicalTocRestoresExactAlbumAndCoverWithoutAnotherLookup() {
        val toc = toc()
        val source = DiscAlbumSession()
        source.onTrackList(toc)
        val cover = byteArrayOf(1, 2)
        source.updateAlbum("Saved", "2000", "Jazz", "Artist", "Comment", "Composer", "2", cover)
        val meta = source.meta!!
        val restored = DiscAlbumSession()
        restored.initialize(source.retain())
        assertTrue(restored.restoreFromService(toc))
        assertSame(toc, restored.toc)
        assertSame(meta, restored.ripMeta(toc))
        assertSame(cover, restored.customCover)
        assertEquals("Comment", restored.comment)
        assertEquals("Composer", restored.composer)
        assertEquals("2", restored.disc)
        val queries = Queries()
        restored.requestMetadata(toc, queries) { fail("No lookup on restoration") }
        assertTrue(queries.results.isEmpty())
        assertNull(restored.retainedAlbum)
    }
    @Test fun equivalentDifferentTocRejectsAndConsumesRetainedSnapshot() {
        val original = toc()
        val source = DiscAlbumSession()
        source.onTrackList(original)
        source.updateAlbum("Old", null, null, null, null, null, null, null)
        val restored = DiscAlbumSession()
        restored.initialize(source.retain())
        val different = toc()
        assertNotSame(original, different)
        assertFalse(restored.restoreFromService(different))
        assertNull(restored.meta)
        assertNull(restored.retainedAlbum)
        assertFalse(restored.restoreFromService(original))
        restored.adoptServiceToc(different)
        val queries = Queries()
        var accepted = 0
        restored.requestMetadata(different, queries) { accepted++ }
        val fresh = AlbumMeta.empty(different)
        fresh.album = "New"
        queries.results.single()(fresh)
        assertSame(fresh, restored.meta)
        assertEquals(1, accepted)
    }
    @Test fun staleLookupAfterDiscChangeIsRejectedByReferenceIdentity() {
        val session = DiscAlbumSession()
        val old = toc()
        session.onTrackList(old)
        val queries = Queries()
        var accepted = 0
        session.requestMetadata(old, queries) { accepted++ }
        val current = toc()
        session.onTrackList(current)
        session.requestMetadata(current, queries) { accepted++ }
        val fresh = AlbumMeta.empty(current)
        queries.results[1](fresh)
        queries.results[0](AlbumMeta.empty(old))
        assertSame(fresh, session.meta)
        assertSame(current, session.toc)
        assertEquals(1, accepted)
    }
    @Test fun lookupAfterDestructionCannotOverwriteCommittedData() {
        val session = DiscAlbumSession()
        val toc = toc()
        session.onTrackList(toc)
        val queries = Queries()
        session.requestMetadata(toc, queries) { fail("Destroyed callback accepted") }
        session.updateAlbum("Local", null, null, null, "C", "P", "3", null)
        val local = session.meta
        session.onDestroyed()
        queries.results.single()(AlbumMeta.empty(toc))
        assertSame(local, session.meta)
        assertEquals("Local", session.albumName())
    }
    @Test fun lookupAfterNoDiscIsIgnoredEvenWithNullIdentity() {
        val session = DiscAlbumSession()
        session.onTrackList(null)
        val queries = Queries()
        session.requestMetadata(null, queries) { fail("No disc callback accepted") }
        session.clearDisc()
        assertTrue("Null TOC must never reach the non-null metadata provider", queries.results.isEmpty())
        assertNull(session.meta)
        assertFalse(session.discPresent)
    }
    @Test fun manualFieldsAndCoverWinAgainstLateMetadataAndRipUsesLiveReference() {
        val session = DiscAlbumSession()
        val toc = toc()
        session.onTrackList(toc)
        val queries = Queries()
        var accepted = 0
        session.requestMetadata(toc, queries) { accepted++ }
        val cover = byteArrayOf(1, 2)
        session.updateAlbum("Local", null, null, null, "Local C", "Local P", "9", cover)
        val local = session.ripMeta(toc)
        val remote = AlbumMeta.empty(toc).also {
            it.album = "Remote"
            it.comment = "Remote C"
            it.composer = "Remote P"
            it.disc = "1"
            it.coverArt = byteArrayOf(8)
        }
        queries.results.single()(remote)
        assertSame(cover, remote.coverArt)
        assertSame(remote, session.ripMeta(toc))
        assertEquals("Local", session.albumName())
        assertEquals("Local C", session.comment)
        assertEquals("Local P", session.composer)
        assertEquals("9", session.disc)
        assertEquals("Local", local.album)
        assertEquals(1, accepted)
        session.updateTrack(0, 1, "Edited", "Soloist")
        assertEquals("Edited", remote.trackTitles[0])
        assertEquals("Soloist", session.trackArtist(0))
    }
    @Test fun serviceRefreshDoesNotResetRequestOrMergeDiscState() {
        val session = DiscAlbumSession()
        val old = toc()
        session.onTrackList(old)
        val queries = Queries()
        session.requestMetadata(old, queries) {}
        val original = AlbumMeta.empty(old)
        queries.results.single()(original)
        val cover = byteArrayOf(1, 2)
        session.updateAlbum("Local", null, null, null, "Old comment", "Old composer", "9", cover)
        assertSame(cover, session.customCover)
        assertSame(cover, original.coverArt)
        val different = toc()
        session.adoptServiceToc(different)
        session.requestMetadata(different, queries) { fail("Unexpected requery") }
        assertSame(original, session.meta)
        assertEquals(1, queries.results.size)
        assertSame(different, session.toc)
        session.clearDisc()
        assertNull(session.meta)
        session.onTrackList(different)
        session.requestMetadata(different, queries) {}
        assertEquals(2, queries.results.size)
        assertEquals("", session.comment)
        assertNull(session.customCover)
    }
    @Test fun absentProviderDoesNotConsumeRequestAndUnknownRipMetadataIsNotCommitted() {
        val session = DiscAlbumSession()
        val toc = toc()
        session.onTrackList(toc)
        session.requestMetadata(toc, null) { fail("No provider") }
        assertFalse(session.metadataRequested)
        val empty = session.ripMeta(toc)
        assertEquals("Unknown Album", empty.album)
        assertEquals("", empty.comment)
        assertNull(session.meta)
        assertNull(session.retain())
        assertNotSame(empty, session.ripMeta(toc))
        val queries = Queries()
        session.requestMetadata(toc, queries) {}
        session.requestMetadata(toc, queries) {}
        assertEquals(1, queries.results.size)
        assertSame(toc, queries.tocs.single())
    }
}

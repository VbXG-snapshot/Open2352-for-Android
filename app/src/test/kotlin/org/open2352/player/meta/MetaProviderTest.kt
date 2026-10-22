package org.open2352.player.meta

import android.content.Context
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.scsi.Toc
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.Shadows
import java.io.*
import java.lang.reflect.InvocationTargetException
import java.net.*
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MetaProviderTest {
    private lateinit var provider: MetaProvider
    private lateinit var cache: File
    private lateinit var toc: Toc

    @Before fun setup() {
        replies.clear(); requests.clear(); transportMismatch.set(null)
        val context: Context = RuntimeEnvironment.getApplication()
        provider = MetaProvider(context)
        val f = MetaProvider::class.java.getDeclaredField("cacheDir").also { it.isAccessible = true }
        cache = f.get(provider) as File
        cache.listFiles()?.forEach { assertTrue(it.delete()) }
        val constructor = Toc::class.java.getDeclaredConstructor(List::class.java).also { it.isAccessible = true }
        toc = constructor.newInstance(mutableListOf<Toc.Track>())
        toc.firstTrack = 1; toc.lastTrack = 2; toc.leadOutLba = 44700
        toc.tracks.add(Toc.Track(1, 0, 15000, true)); toc.tracks.add(Toc.Track(2, 15000, 44700, true))
    }
    @After fun verifyOfflineTransport() {
        assertNull("offline request mismatch", transportMismatch.get())
        assertTrue("all expected requests consumed", replies.isEmpty())
    }
    @Test fun exactDiscIdsIncludeLeadInAndTrackOffsets() {
        assertEquals("06025402", stat("freedbDiscId", Toc::class.java, toc))
        assertEquals("LuWLmXq2lpkPneXyJ1wuO6EPrxo-", stat("musicBrainzDiscId", Toc::class.java, toc))
        assertEquals(596, stat("totalSeconds", Toc::class.java, toc))
        toc.leadOutLba = -1; assertEquals(0, stat("totalSeconds", Toc::class.java, toc))
    }
    @Test fun cddbExactMultipleAndMalformedResponsesRetainTrailingEmptySplitContract() {
        assertArrayEquals(arrayOf("rock", "abc"), stat("parseQueryResponse", String::class.java, "200 rock abc Artist\r\n") as Array<*>?)
        assertArrayEquals(arrayOf("jazz", "def"), stat("parseQueryResponse", String::class.java, "211 matches\rjazz def first\rrock abc second\r.") as Array<*>?)
        assertArrayEquals(arrayOf("", "rock"), stat("parseQueryResponse", String::class.java, "200  rock abc") as Array<*>?)
        for (value in arrayOf(null, "", "202 no match", "210 matches\n.", "200 rock", "210\nrock ")) assertNull(stat("parseQueryResponse", String::class.java, value))
    }
    @Test fun cddbReadConcatenatesContinuationAndStopsAtTerminator() {
        val fields = stat("parseReadResponse", String::class.java, String(fixture("cddb-read.txt"), Charsets.UTF_8)) as Map<*, *>
        val meta = call(null, "metaFromCddb", arrayOf(Map::class.java, String::class.java, Toc::class.java), fields, "rock", toc) as AlbumMeta
        assertEquals("Artist", meta.artist); assertEquals("Album", meta.album); assertEquals("2001", meta.year); assertEquals("rock", meta.genre)
        assertEquals(listOf("First", "Track 2"), meta.trackTitles)
        assertNull(stat("parseReadResponse", String::class.java, "500 error")); assertNull(stat("parseReadResponse", String::class.java, null))
    }
    @Test fun asciiTrimDoesNotStripNonbreakingWhitespace() {
        val fields = mutableMapOf("DTITLE" to "\u00a0Album\u00a0")
        val meta = call(null, "metaFromCddb", arrayOf(Map::class.java, String::class.java, Toc::class.java), fields, "rock", toc) as AlbumMeta
        assertEquals("\u00a0Album\u00a0", meta.album)
    }
    @Test fun jsonSelectsMatchingMediumAndRecordingFallback() {
        val release = JSONObject(String(fixture("musicbrainz.json"), Charsets.UTF_8)).getJSONArray("releases").getJSONObject(0)
        assertEquals("One & Two", stat("artistCredit", JSONArray::class.java, release.getJSONArray("artist-credit")))
        assertEquals(listOf("  First  ", "Second"), call(null, "mbTrackTitles", arrayOf(JSONObject::class.java, Int::class.javaPrimitiveType!!), release, 2))
        assertEquals(listOf("Wrong medium"), call(null, "mbTrackTitles", arrayOf(JSONObject::class.java, Int::class.javaPrimitiveType!!), release, 3))
    }
    @Test fun secondDiscWithSameTrackCountUsesItsDiscIdNotFirstMedium() {
        respond(MB_URL, 200, """{"releases":[{"id":"release-one","title":"Two discs","media":[
            {"position":1,"discs":[{"id":"other-disc"}],"tracks":[{"title":"Disc 1 A"},{"title":"Disc 1 B"}]},
            {"position":2,"discs":[{"id":"LuWLmXq2lpkPneXyJ1wuO6EPrxo-"}],"tracks":[{"title":"Disc 2 A"},{"title":"Disc 2 B"}]}
        ]}]}""")
        respondCover()
        val fetched = lookup().meta!!
        assertEquals(listOf("Disc 2 A", "Disc 2 B"), fetched.trackTitles)
        assertEquals("2", fetched.disc)
        val cached = lookup().meta!!
        assertEquals(listOf("Disc 2 A", "Disc 2 B"), cached.trackTitles)
        assertEquals("2", cached.disc)
        assertRequests(MB_URL, COVER_URL)
    }
    @Test fun differentTocWithSameFreedbIdDoesNotReuseOtherDiscCache() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null))
        respondCover()
        assertEquals("MusicBrainz", lookup().meta!!.source)
        // Nine-second offset shift preserves the digit-sum freedb checksum (202 -> 211).
        toc.tracks[1] = Toc.Track(2, 15675, 44700, true)
        assertEquals("06025402", stat("freedbDiscId", Toc::class.java, toc))
        val discId = stat("musicBrainzDiscId", Toc::class.java, toc) as String
        assertNotEquals("LuWLmXq2lpkPneXyJ1wuO6EPrxo-", discId)
        respond("https://musicbrainz.org/ws/2/discid/$discId?fmt=json&inc=artists+recordings", 404, "missing")
        respond("https://gnudb.gnudb.org/~cddb/cddb.cgi?cmd=cddb+query+06025402+2+150+15825+596&hello=user+localhost+Open2352+1.0&proto=6", 200, "202 no match")
        assertNull(lookup().meta)
        toc.tracks[1] = Toc.Track(2, 15000, 44700, true)
        assertEquals(listOf("First", "Second"), lookup().meta!!.trackTitles)
    }
    @Test fun unmatchedDiscIdNeverBorrowsAnotherMediumTitles() {
        val release = JSONObject("""{"media":[{"discs":[{"id":"other-disc"}],"tracks":[{"title":"Wrong A"},{"title":"Wrong B"}]}]}""")
        assertEquals(emptyList<String>(), call(null, "mbTrackTitles",
            arrayOf(JSONObject::class.java, Int::class.javaPrimitiveType!!, String::class.java),
            release, 2, "LuWLmXq2lpkPneXyJ1wuO6EPrxo-"))
    }
    @Test fun oldWrongMediumCacheDoesNotPreventCorrectedLookup() {
        val old = AlbumMeta().also { it.source = "MusicBrainz"; it.trackTitles.add("Wrong disc") }
        call(provider, "saveCache", arrayOf(String::class.java, AlbumMeta::class.java), "06025402", old)
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null))
        respondCover()
        assertEquals(listOf("First", "Second"), lookup().meta!!.trackTitles)
    }
    @Test fun musicBrainzFirstFetchesCoverAndCachesOnWorker() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respondCover()
        val result = lookup(); assertNull(result.error); assertEquals("MusicBrainz", result.meta!!.source)
        assertEquals("唱片 Café", result.meta!!.album); assertEquals("1999", result.meta!!.year)
        assertEquals(listOf("First", "Second"), result.meta!!.trackTitles); assertArrayEquals(coverBytes(), result.meta!!.coverArt)
        assertRequests(MB_URL, COVER_URL); assertEquals("meta-lookup", requests[0].thread)
        val cached = lookup(); assertEquals("MusicBrainz", cached.meta!!.source); assertNull(cached.error)
        assertEquals(result.meta!!.album, cached.meta!!.album); assertEquals(result.meta!!.artist, cached.meta!!.artist)
        assertEquals(result.meta!!.year, cached.meta!!.year); assertEquals(result.meta!!.trackTitles, cached.meta!!.trackTitles)
        assertArrayEquals(result.meta!!.coverArt, cached.meta!!.coverArt); assertRequests(MB_URL, COVER_URL)
    }
    @Test fun musicBrainz404FallsBackToLatin1GnudbAndExactCommands() {
        respond(MB_URL, 404, "missing"); respond(GNU_QUERY_URL, 200, "200 rock 06025402 Artist")
        replies.add(Response(GNU_READ_URL, 200, "210 follows\nDTITLE=Artiste / Café\nTTITLE0=Été\n.\n".toByteArray(Charsets.ISO_8859_1), null, null))
        val result = lookup(); assertEquals("gnudb", result.meta!!.source); assertEquals("Café", result.meta!!.album); assertEquals("Été", result.meta!!.trackTitles[0])
        assertNull(result.error); assertEquals("Artiste", result.meta!!.artist)
        assertEquals(listOf("Été", "Track 2"), result.meta!!.trackTitles); assertRequests(MB_URL, GNU_QUERY_URL, GNU_READ_URL)
    }
    @Test fun malformedJsonPermitsGnudbFallback() {
        respond(MB_URL, 200, "{broken"); respond(GNU_QUERY_URL, 200, "202 no match")
        val result = lookup(); assertNull(result.meta)
        assertTrue(result.error.orEmpty().contains("解析")); assertRequests(MB_URL, GNU_QUERY_URL)
    }
    @Test fun timeoutPermitsGnudbFallback() {
        replies.add(Response(MB_URL, 0, ByteArray(0), null, SocketTimeoutException("timed out")))
        respond(GNU_QUERY_URL, 200, "202 no match"); val result = lookup(); assertNull(result.meta)
        assertEquals("MusicBrainz: timed out；gnudb: 无此碟记录", result.error); assertRequests(MB_URL, GNU_QUERY_URL)
        assertTrue(requests[0].disconnected)
    }
    @Test fun coverFailureIsNonfatalAndBothHttpFailuresAreReportedInOrder() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respond(COVER_URL, 503, "no cover")
        val result = lookup(); assertNotNull(result.meta); assertNull(result.error); assertNull(result.meta!!.coverArt)
        assertRequests(MB_URL, COVER_URL)
        for (file in cache.listFiles()!!) assertTrue(file.delete())
        requests.clear(); respond(MB_URL, 503, "mb failed"); respond(GNU_QUERY_URL, 500, "gnu failed")
        val failed = lookup(); assertNull(failed.meta)
        assertEquals("MusicBrainz: HTTP 503；gnudb: HTTP 500", failed.error); assertRequests(MB_URL, GNU_QUERY_URL)
    }
    @Test fun missingCoverInMusicBrainzCacheIsRetriedWithoutLosingCachedMetadata() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null))
        respond(COVER_URL, 503, "temporary cover failure")
        val initial = lookup().meta!!
        assertNull(initial.coverArt)
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null))
        respondCover()
        val recovered = lookup().meta!!
        assertArrayEquals(coverBytes(), recovered.coverArt)
        assertEquals(initial.trackTitles, recovered.trackTitles)
        assertEquals(initial.disc, recovered.disc)
        assertEquals(initial.album, recovered.album)
        assertArrayEquals(recovered.coverArt, lookup().meta!!.coverArt)
        assertRequests(MB_URL, COVER_URL, MB_URL, COVER_URL)
    }
    @Test fun missingCoverRetryFailureStillReturnsCachedMusicBrainzMetadata() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null))
        respond(COVER_URL, 503, "temporary cover failure")
        val initial = lookup().meta!!
        respond(MB_URL, 503, "metadata unavailable")
        val retry = lookup()
        assertNull(retry.error)
        assertEquals(initial.trackTitles, retry.meta!!.trackTitles)
        assertNull(retry.meta!!.coverArt)
        assertRequests(MB_URL, COVER_URL, MB_URL)
    }
    @Test fun cacheNewRoundtripEscapesUtf8NullsAndCover() {
        val meta = AlbumMeta(); meta.album = "唱片 + /\n"; meta.artist = "Café"; meta.source = "MusicBrainz"
        meta.trackTitles.add("first\nsecond"); meta.trackTitles.add(null); meta.coverArt = byteArrayOf(0, 1, -1)
        call(provider, "saveCache", arrayOf(String::class.java, AlbumMeta::class.java), "round", meta)
        val restored = call(provider, "loadCache", arrayOf(String::class.java), "round") as AlbumMeta
        assertEquals(meta.album, restored.album); assertEquals(meta.artist, restored.artist); assertEquals(meta.source, restored.source)
        assertEquals("", restored.year); assertEquals(listOf("first\nsecond", ""), restored.trackTitles); assertArrayEquals(meta.coverArt, restored.coverArt)
        assertTrue(String(Files.readAllBytes(File(cache, "round.meta").toPath()), Charsets.UTF_8).startsWith("#open2352-meta-v3"))
    }
    @Test fun cachedCombinedDiscNumberIsReadAsPlainNumberWithoutLosingCover() {
        File(cache, "combined.meta").writeText("#open2352-meta-v3\nMusicBrainz\n2%2F2\nAlbum\nArtist\n2020\n\nTitle\n")
        File(cache, "combined.cover").writeBytes(byteArrayOf(1, 2, 3))
        val restored = call(provider, "loadCache", arrayOf(String::class.java), "combined") as AlbumMeta
        assertEquals("2", restored.disc)
        assertEquals(listOf("Title"), restored.trackTitles)
        assertArrayEquals(byteArrayOf(1, 2, 3), restored.coverArt)
    }
    @Test fun cacheOldFormatMissingAndMalformedEscapesRemainCompatible() {
        Files.write(File(cache, "old.meta").toPath(), fixture("cache-old.meta"))
        val old = call(provider, "loadCache", arrayOf(String::class.java), "old") as AlbumMeta
        assertNull(old.source); assertEquals("Old Album", old.album); assertEquals(listOf("First\nline", "Second"), old.trackTitles)
        assertNull(call(provider, "loadCache", arrayOf(String::class.java), "missing"))
        assertEquals("%invalid", stat("dec", String::class.java, "%invalid")); assertEquals("", stat("dec", String::class.java, null))
        assertEquals("a%2Bb+%2F", stat("enc", String::class.java, "a+b /"))
    }
    @Test fun redirectsResolveRelativeUrlsAndCloseEveryConnection() {
        val urls = arrayOf("http://fixture.test/dir/start", "http://fixture.test/dir/next301", "https://fixture.test/secure/next302",
            "https://fixture.test/next303", "http://fixture.test/down/next307", "http://fixture.test/down/next308?image=1")
        val locations = arrayOf("next301", "https://fixture.test/secure/next302", "../next303", "http://fixture.test/down/next307", "next308?image=1")
        val codes = intArrayOf(301, 302, 303, 307, 308)
        for (i in codes.indices) replies.add(Response(urls[i], codes[i], ByteArray(0), locations[i], null))
        respond(urls[5], 200, "ok"); assertArrayEquals("ok".toByteArray(Charsets.UTF_8), get(urls[0])); assertRequests(*urls)
        for (connection in requests) {
            assertTrue(connection.disconnected); assertEquals(10000, connection.connectTimeout); assertEquals(10000, connection.readTimeout)
            assertFalse(connection.instanceFollowRedirects); assertEquals("Open2352/1.0", connection.getRequestProperty("User-Agent"))
        }
        assertTrue(requests[5].stream.closed)
    }
    @Test fun coverRedirectNeverDowngradesToPlainHttp() {
        replies.add(Response(COVER_URL, 302, ByteArray(0), "http://coverartarchive.org/insecure", null))
        assertNull(stat("fetchCover", String::class.java, "release-one"))
        assertRequests(COVER_URL)
        assertTrue(requests.single().disconnected)
    }
    @Test fun redirectCapAndMissingLocationThrowStatus() {
        val urls = arrayOf("https://fixture.test/start", "https://fixture.test/loop", "https://fixture.test/loop", "https://fixture.test/loop", "https://fixture.test/loop", "https://fixture.test/loop")
        for (url in urls) replies.add(Response(url, 302, ByteArray(0), "/loop", null))
        val error = assertThrows(IOException::class.java) { get(urls[0]) }; assertEquals("HTTP 302", stat("reason", Throwable::class.java, error))
        assertRequests(*urls); for (connection in requests) assertTrue(connection.disconnected)
        requests.clear(); respond("http://fixture.test/start", 301, "")
        val missing = assertThrows(IOException::class.java) { get("http://fixture.test/start") }
        assertEquals("HTTP 301", stat("reason", Throwable::class.java, missing))
        assertRequests("http://fixture.test/start"); assertTrue(requests[0].disconnected)
    }
    @Test fun httpErrorsAndReadFailuresCloseStreamsAndDisconnect() {
        respond("http://fixture.test/error", 500, "error body"); assertThrows(IOException::class.java) { get("http://fixture.test/error") }
        assertTrue(requests[0].stream.closed); assertTrue(requests[0].disconnected)
        val broken = object : InputStream() {
            var closed = false
            override fun read(): Int { throw IOException("read fail") }
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { stat("readAll", InputStream::class.java, broken) }
        stat("closeQuietly", Closeable::class.java, Closeable { throw IOException("ignored") }); stat("closeQuietly", Closeable::class.java, null)
        assertEquals("IOException", stat("reason", Throwable::class.java, IOException()))
    }
    @Test fun readAllClosesOnSuccessAndFailure() {
        val stream = TrackingStream(byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), stat("readAll", InputStream::class.java, stream) as ByteArray); assertTrue(stream.closed)
        val closed = booleanArrayOf(false)
        val broken = object : InputStream() {
            override fun read(): Int { throw IOException("broken") }
            override fun close() { closed[0] = true }
        }
        assertThrows(IOException::class.java) { stat("readAll", InputStream::class.java, broken) }; assertTrue(closed[0])
    }
    @Test fun lookupNullArgumentsKeepIllegalArgumentException() {
        val cb: MetaProvider.Callback = Result()
        assertEquals("toc/callback == null", assertThrows(IllegalArgumentException::class.java) { provider.lookupAsync(null, cb) }.message)
        assertThrows(IllegalArgumentException::class.java) { provider.lookupAsync(toc, null) }
        assertThrows(NullPointerException::class.java) { MetaProvider(null) }
    }
    @Test fun refreshBypassesCacheAndReportsCoverHttpFailureWithPartialSuccess() {
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respondCover()
        lookup()
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respond(COVER_URL, 503, "failed")
        var delivered: MetadataResult? = null
        provider.lookupReportAsync(toc, true) { delivered = it }
        for (worker in Thread.getAllStackTraces().keys) if (worker.name == "meta-lookup") worker.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(delivered!!.meta)
        assertEquals(FailureKind.HTTP, delivered!!.report.failures.single().kind)
        assertEquals("专辑封面", delivered!!.report.failures.single().stage)
        assertEquals(503, delivered!!.report.failures.single().code)
        assertFalse(requests[2].useCaches)
        assertEquals("no-cache", requests[2].getRequestProperty("Cache-Control"))
        assertRequests(MB_URL, COVER_URL, MB_URL, COVER_URL)
    }
    @Test fun structuredLookupReportsSpecificMissingTrackAndKeepsItAbsentForMerge() {
        respond(MB_URL, 200, """{"releases":[{"id":"release-one","title":"Album","media":[{"discs":[{"id":"LuWLmXq2lpkPneXyJ1wuO6EPrxo-"}],"tracks":[{"title":"Good"},{}]}]}]}""")
        respondCover()
        val result = reportLookup()
        assertNull(result.meta!!.trackTitles[1])
        assertEquals("第 2 首曲目标签", result.report.failures.single().stage)
        assertEquals(FailureKind.MISSING, result.report.failures.single().kind)
        assertFalse(result.report.failures.any { it.stage.contains("流派") || it.stage.contains("年份") })
    }
    @Test fun structuredLookupDistinguishesGnudbProtocolErrorFromMissingRecord() {
        respond(MB_URL, 404, "missing"); respond(GNU_QUERY_URL, 200, "500 server failure")
        val result = reportLookup()
        val failure = result.report.failures.last()
        assertEquals(FailureKind.OTHER, failure.kind)
        assertEquals(500, failure.code)
        assertTrue(failure.detail.contains("500 server failure"))
    }
    @Test fun structuredLookupKeepsAlbumWhenAllTrackLabelsAreMissing() {
        respond(MB_URL, 200, """{"releases":[{"id":"release-one","title":"Usable album","media":[]}]}""")
        respondCover()
        val result = reportLookup()
        assertEquals("Usable album", result.meta!!.album)
        assertEquals(listOf(null, null), result.meta!!.trackTitles)
        assertEquals(listOf("第 1 首曲目标签", "第 2 首曲目标签"), result.report.failures.map { it.stage })
    }
    @Test fun missingRecordRetainsOriginalHttpStatus() {
        respond(MB_URL, 404, "missing"); respond(GNU_QUERY_URL, 200, "202 no match")
        val result = reportLookup()
        assertEquals(FailureKind.MISSING, result.report.failures.first().kind)
        assertEquals(404, result.report.failures.first().code)
        assertTrue(result.report.failures.first().detail.contains("HTTP 404"))
    }
    @Test fun truncatedCacheIsReportedAndNetworkMetadataRepairsIt() {
        File(cache, "discid-v4-LuWLmXq2lpkPneXyJ1wuO6EPrxo-.meta").writeText("#open2352-meta-v3\nMusicBrainz\n1\n")
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respondCover()
        var result: MetadataResult? = null
        provider.lookupReportAsync(toc, false) { result = it }
        for (worker in Thread.getAllStackTraces().keys) if (worker.name == "meta-lookup") worker.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("唱片 Café", result!!.meta!!.album)
        assertEquals(FailureKind.CACHE, result!!.report.failures.single().kind)
    }
    @Test fun invalidAndEmptyCoverResponsesPreservePreviousDownloadedCoverAndCache() {
        val session = org.open2352.player.ui.album.DiscAlbumSession().also { it.onTrackList(toc) }
        val lookup = object : org.open2352.player.ui.album.DiscAlbumSession.Lookup {
            override fun lookup(toc: Toc?, result: (AlbumMeta?) -> Unit) = error("report only")
            override fun lookupReport(toc: Toc?, bypassCache: Boolean, result: (MetadataResult) -> Unit) {
                provider.lookupReportAsync(toc!!, bypassCache, result)
            }
        }
        replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respondCover()
        session.requestMetadata(toc, lookup) {}; awaitWorker()
        val original = session.meta!!.coverArt!!
        val coverFile = File(cache, "discid-v4-LuWLmXq2lpkPneXyJ1wuO6EPrxo-.cover")
        for (body in listOf("<html>not an image</html>", "")) {
            replies.add(Response(MB_URL, 200, fixture("musicbrainz.json"), null, null)); respond(COVER_URL, 200, body)
            session.refreshMetadata(lookup) {}; awaitWorker()
            assertArrayEquals(original, session.meta!!.coverArt)
            assertArrayEquals(original, coverFile.readBytes())
            val failure = session.pendingReport!!.failures.single()
            assertEquals(FailureKind.PARSE, failure.kind); assertEquals("专辑封面", failure.stage)
        }
    }
    @Test fun malformedSuccessfulGnudbQueryIsParseFailureWithOriginalCode() {
        respond(MB_URL, 404, "missing"); respond(GNU_QUERY_URL, 200, "200 rock")
        val failure = reportLookup().report.failures.last()
        assertEquals(FailureKind.PARSE, failure.kind); assertEquals(200, failure.code)
        assertTrue(failure.detail.contains("200 rock"))
    }
    @Test fun truncatedSuccessfulGnudbReadIsParseFailureWithOriginalCode() {
        respond(MB_URL, 404, "missing"); respond(GNU_QUERY_URL, 200, "200 rock 06025402 Artist")
        respond(GNU_READ_URL, 200, "210 follows\nDTITLE=Artist / Album\nTTITLE0=First\n")
        val failure = reportLookup().report.failures.last()
        assertEquals(FailureKind.PARSE, failure.kind); assertEquals(210, failure.code)
        assertTrue(failure.detail.contains("210 follows")); assertTrue(failure.detail.contains("终止"))
    }
    private fun awaitWorker() {
        for (worker in Thread.getAllStackTraces().keys) if (worker.name == "meta-lookup") worker.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    private fun respondCover() { replies.add(Response(COVER_URL, 200, coverBytes(), null, null)) }
    private fun coverBytes(): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle(); output.toByteArray()
        }
    }
    private fun reportLookup(): MetadataResult {
        var result: MetadataResult? = null
        provider.lookupReportAsync(toc, true) { result = it }
        for (worker in Thread.getAllStackTraces().keys) if (worker.name == "meta-lookup") worker.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        return result!!
    }
    private fun lookup(): Result {
        val result = Result(); provider.lookupAsync(toc, result)
        // Join real worker before callbacks: no later post can escape exactly-once assertion.
        for (worker in Thread.getAllStackTraces().keys) if (worker.name == "meta-lookup") {
            worker.join(TimeUnit.SECONDS.toMillis(5)); assertFalse("lookup worker terminated", worker.isAlive)
        }
        assertEquals("callbacks must be queued until main looper is idled", 0, result.results.get() + result.errors.get())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("terminal callback delivered", result.done.await(1, TimeUnit.SECONDS))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("exactly one terminal callback", 1, result.results.get() + result.errors.get())
        assertEquals("every callback runs on main thread", 0, result.offMain.get())
        if (result.results.get() == 1) { assertNotNull(result.meta); assertNull(result.error) }
        else { assertNull(result.meta); assertNotNull(result.error) }
        assertNull("offline request mismatch", transportMismatch.get()); assertTrue("all expected requests consumed", replies.isEmpty())
        return result
    }
    private class Result : MetaProvider.Callback {
        @Volatile var meta: AlbumMeta? = null
        @Volatile var error: String? = null
        val results = AtomicInteger(); val errors = AtomicInteger(); val offMain = AtomicInteger()
        val done = CountDownLatch(1)
        private fun delivered() {
            if (Looper.myLooper() != Looper.getMainLooper() || Thread.currentThread() != Looper.getMainLooper().thread) offMain.incrementAndGet()
            done.countDown()
        }
        override fun onResult(meta: AlbumMeta?) { this.meta = meta; results.incrementAndGet(); delivered() }
        override fun onError(message: String?) { error = message; errors.incrementAndGet(); delivered() }
    }
    private class Response(val expectedUrl: String, val code: Int, val body: ByteArray, val location: String?, val failure: IOException?)
    private class TrackingStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() { closed = true; super.close() }
    }
    private class Connection(url: URL, val response: Response) : HttpURLConnection(url) {
        val stream = TrackingStream(response.body)
        val thread = Thread.currentThread().name
        var disconnected = false
        override fun getResponseCode(): Int { response.failure?.let { throw it }; return response.code }
        override fun getHeaderField(key: String?): String? = if (key == "Location") response.location else null
        override fun getInputStream(): InputStream = stream
        override fun getErrorStream(): InputStream = stream
        override fun disconnect() { disconnected = true }
        override fun usingProxy(): Boolean = false
        override fun connect() {}
    }
    companion object {
        private val replies = ConcurrentLinkedQueue<Response>()
        private val requests: MutableList<Connection> = Collections.synchronizedList(mutableListOf())
        private const val MB_URL = "https://musicbrainz.org/ws/2/discid/LuWLmXq2lpkPneXyJ1wuO6EPrxo-?fmt=json&inc=artists+recordings"
        private const val COVER_URL = "https://coverartarchive.org/release/release-one/front-250"
        private const val GNU_QUERY_URL = "https://gnudb.gnudb.org/~cddb/cddb.cgi?cmd=cddb+query+06025402+2+150+15150+596&hello=user+localhost+Open2352+1.0&proto=6"
        private const val GNU_READ_URL = "https://gnudb.gnudb.org/~cddb/cddb.cgi?cmd=cddb+read+rock+06025402&hello=user+localhost+Open2352+1.0&proto=6"
        private val transportMismatch = AtomicReference<String>()
        @JvmStatic @BeforeClass fun installOfflineTransport() {
            URL.setURLStreamHandlerFactory { protocol ->
                if (protocol == "http" || protocol == "https") object : URLStreamHandler() {
                    override fun openConnection(url: URL): URLConnection {
                        if (url.host !in listOf("musicbrainz.org", "gnudb.gnudb.org", "coverartarchive.org", "fixture.test")) throw IOException("Unexpected network: $url")
                        val response = replies.poll()
                        if (response == null) {
                            transportMismatch.compareAndSet(null, "No offline response: $url"); throw IOException("No offline response: $url")
                        }
                        if (response.expectedUrl != url.toString()) {
                            val mismatch = "Expected request ${response.expectedUrl} but was $url"
                            transportMismatch.compareAndSet(null, mismatch); throw IOException(mismatch)
                        }
                        val connection = Connection(url, response); requests.add(connection); return connection
                    }
                } else null
            }
        }
        private fun call(target: Any?, name: String, types: Array<Class<*>>, vararg args: Any?): Any? {
            val method = MetaProvider::class.java.getDeclaredMethod(name, *types).also { it.isAccessible = true }
            try { return method.invoke(target, *args) }
            catch (e: InvocationTargetException) {
                val cause = e.cause!!
                if (cause is Exception) throw cause
                throw cause as Error
            }
        }
        private fun stat(name: String, type: Class<*>, arg: Any?): Any? = call(null, name, arrayOf(type), arg)
        private fun fixture(name: String): ByteArray {
            MetaProviderTest::class.java.getResourceAsStream("/meta/$name").use { input ->
                assertNotNull(name, input)
                val out = ByteArrayOutputStream(); val buf = ByteArray(1024)
                while (true) { val n = input!!.read(buf); if (n == -1) break; out.write(buf, 0, n) }
                return out.toByteArray()
            }
        }
        private fun respond(url: String, code: Int, body: String) { replies.add(Response(url, code, body.toByteArray(Charsets.UTF_8), null, null)) }
        private fun assertRequests(vararg expected: String) {
            val actual = mutableListOf<String>()
            synchronized(requests) { for (request in requests) actual.add(request.url.toString()) }
            assertEquals(expected.toList(), actual)
        }
        private fun get(url: String): ByteArray = stat("httpGet", String::class.java, url) as ByteArray
    }
}

package org.open2352.player.meta

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.open2352.player.scsi.Toc
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale

/** Background metadata lookup: MusicBrainz first, gnudb fallback, disk cache and main-thread callbacks. */
open class MetaProvider(ctx: Context?) {
    interface Callback {
        fun onResult(meta: AlbumMeta?)
        fun onError(message: String?)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cacheDir: File

    init {
        var base = ctx!!.getExternalFilesDir(null)
        if (base == null) base = ctx.cacheDir
        cacheDir = File(base, "meta_cache")
        if (!cacheDir.isDirectory && !cacheDir.mkdirs()) Log.w(TAG, "无法创建缓存目录: $cacheDir")
    }

    open fun lookupAsync(toc: Toc?, cb: Callback?) {
        if (toc == null || cb == null) throw IllegalArgumentException("toc/callback == null")
        Thread({ doLookup(toc, cb) }, "meta-lookup").start()
    }

    open fun lookupReportAsync(toc: Toc, bypassCache: Boolean, callback: (MetadataResult) -> Unit) {
        Thread({
            val report = MetadataReport(musicBrainzDiscId(toc), bypassCache)
            activeReport.set(report)
            try {
                doLookup(toc, object : Callback {
                    override fun onResult(meta: AlbumMeta?) { callback(MetadataResult(meta, report)) }
                    override fun onError(message: String?) { callback(MetadataResult(null, report)) }
                })
            } catch (e: Exception) {
                report.failures.add(MetadataFailure.from("metadata", "其他", e))
                mainHandler.post { callback(MetadataResult(null, report)) }
            } finally { activeReport.remove() }
        }, "meta-lookup").start()
    }

    private fun doLookup(toc: Toc, cb: Callback) {
        val freedbId = freedbDiscId(toc)
        Log.d(TAG, "lookup start: freedbId=$freedbId tracks=${toc.trackCount()}")
        // Versioned exact-TOC key: legacy caches may contain titles from the wrong medium.
        val cacheKey = "discid-v4-" + musicBrainzDiscId(toc)
        val cached = if (activeReport.get()?.bypassCache == true) null else loadCache(cacheKey)
        activeReport.get()?.events?.add(if (cached != null) "cache hit $cacheKey" else "cache miss/bypass $cacheKey")
        if (cached != null) {
            Log.d(TAG, "cache hit: $freedbId source=${cached.source}")
            // Text metadata is usable even when an earlier cover request failed.
            // Resolve the release from this exact DiscID; never borrow another disc's cover.
            if (cached.source == "MusicBrainz" && cached.coverArt?.isNotEmpty() != true) {
                try {
                    Log.d(TAG, "cached MusicBrainz cover missing; retry: $cacheKey")
                    val release = queryMusicBrainz(toc)
                    val cover = release?.let { fetchCover(it.releaseId) }
                    if (cover != null && cover.isNotEmpty()) {
                        cached.coverArt = cover
                        saveCache(cacheKey, cached)
                        Log.d(TAG, "cached cover repaired: $cacheKey bytes=${cover.size}")
                    }
                } catch (e: Exception) {
                    recordFailure("MusicBrainz", "专辑封面", e)
                    Log.w(TAG, "缓存封面补取失败，保留已有元数据: " + reason(e))
                }
            }
            postResult(cb, cached)
            return
        }
        val failures = ArrayList<String>()
        var meta: AlbumMeta? = null
        try {
            val mb = queryMusicBrainz(toc)
            if (mb == null) {
                Log.d(TAG, "MusicBrainz: 无此碟记录")
                failures.add("MusicBrainz: 无此碟记录")
                missing("MusicBrainz", "专辑标签")
            } else {
                meta = mb.meta
                meta.coverArt = fetchCover(mb.releaseId)
            }
        } catch (e: Exception) {
            Log.w(TAG, "MusicBrainz 查询失败: " + reason(e), e)
            failures.add("MusicBrainz: " + reason(e))
            recordFailure("MusicBrainz", "专辑标签", e)
        }
        if (meta == null) {
            try {
                meta = queryGnudb(toc, freedbId)
                if (meta == null) {
                    Log.d(TAG, "gnudb: 无此碟记录")
                    failures.add("gnudb: 无此碟记录")
                    missing("gnudb", "专辑标签")
                } else meta.source = "gnudb"
            } catch (e: Exception) {
                Log.w(TAG, "gnudb 查询失败: " + reason(e), e)
                failures.add("gnudb: " + reason(e))
                recordFailure("gnudb", "专辑标签", e)
            }
        }
        if (meta != null) {
            saveCache(cacheKey, meta)
            postResult(cb, meta)
        } else postError(cb, joinFailures(failures))
    }

    @Throws(IOException::class)
    private fun queryGnudb(toc: Toc, freedbId: String): AlbumMeta? {
        val query = StringBuilder("cddb query ").append(freedbId).append(' ').append(toc.trackCount())
        for (i in 0 until toc.trackCount()) query.append(' ').append(toc.getTrack(i).startLba + FRAME_OFFSET)
        query.append(' ').append(totalSeconds(toc))
        val queryBody = gnudbCmd(query.toString())
        checkGnudbStatus(queryBody, setOf(200, 210, 211, 202))
        if (queryBody.take(3) == "202") return null
        val match = parseQueryResponse(queryBody)
            ?: throw malformedGnudb(queryBody, "查询记录格式不完整")
        if (match.any { it.isBlank() }) throw malformedGnudb(queryBody, "查询记录格式不完整")
        if (queryBody.take(3) in setOf("210", "211") && !hasGnudbTerminator(queryBody))
            throw malformedGnudb(queryBody, "查询列表缺少终止符 .")
        val readBody = gnudbCmd("cddb read " + match[0] + " " + match[1])
        checkGnudbStatus(readBody, setOf(210, 401))
        if (readBody.take(3) == "401") return null
        if (!hasGnudbTerminator(readBody)) throw malformedGnudb(readBody, "读取记录缺少终止符 .")
        val fields = parseReadResponse(readBody)
            ?: throw malformedGnudb(readBody, "读取记录格式无效")
        val meta = metaFromCddb(fields, match[0], toc)
        if (activeReport.get() != null) {
            for (i in 0 until toc.trackCount()) if (fields["TTITLE$i"].isNullOrBlank()) {
                meta.trackTitles[i] = null
                missing("gnudb", "第 ${toc.getTrack(i).number} 首曲目标签")
            }
        }
        return meta
    }

    private fun hasGnudbTerminator(body: String) = body.lineSequence().any { it.trim() == "." }
    private fun malformedGnudb(body: String, reason: String): MetadataParseException {
        val first = body.lineSequence().firstOrNull().orEmpty()
        return MetadataParseException("gnudb $reason；原始响应：$first", code = first.take(3).toIntOrNull())
    }
    private fun checkGnudbStatus(body: String, accepted: Set<Int>) {
        val first = body.lineSequence().firstOrNull().orEmpty()
        val code = first.take(3).toIntOrNull()
        activeReport.get()?.events?.add("gnudb protocol: $first")
        if (code == null) throw MetadataParseException("gnudb 响应解析失败: $first")
        if (code !in accepted) throw GnudbException(code, first)
    }
    private class GnudbException(val status: Int, message: String) : IOException(message)
    private class MbResult(val meta: AlbumMeta, val releaseId: String)

    @Throws(IOException::class)
    private fun queryMusicBrainz(toc: Toc): MbResult? {
        val discId = musicBrainzDiscId(toc)
        Log.d(TAG, "musicbrainz disc id=$discId")
        val body: ByteArray
        try {
            body = httpGet(MB_DISCID_URL + discId + "?fmt=json&inc=artists+recordings")
        } catch (e: HttpStatusException) {
            if (e.code == 404) {
                activeReport.get()?.failures?.add(MetadataFailure.from("MusicBrainz", "专辑标签", e).copy(kind = FailureKind.MISSING))
                return null
            }
            throw e
        }
        try {
            val json = JSONObject(String(body, charset("UTF-8")))
            val releases = json.optJSONArray("releases")
            if (releases == null || releases.length() == 0) return null
            val rel = releases.getJSONObject(0)
            val mbid = rel.optString("id", "")
            if (mbid.isEmpty()) return null
            val meta = AlbumMeta()
            meta.source = "MusicBrainz"
            meta.album = rel.optString("title", "")
            meta.artist = artistCredit(rel.optJSONArray("artist-credit"))
            val date = rel.optString("date", "")
            meta.year = if (date.length >= 4) date.substring(0, 4) else date
            meta.genre = ""
            val titles = mbTrackTitles(rel, toc.trackCount(), discId)
            val media = rel.optJSONArray("media")
            for (i in 0 until (media?.length() ?: 0)) {
                val medium = media?.optJSONObject(i) ?: continue
                val discs = medium.optJSONArray("discs")
                for (j in 0 until (discs?.length() ?: 0)) {
                    if (discs?.optJSONObject(j)?.optString("id") != discId) continue
                    val position = medium.optInt("position", 0)
                    if (position > 0) meta.disc = position.toString()
                    break
                }
                if (meta.disc != null) break
            }
            if (titles.isEmpty() && activeReport.get() == null) return null
            for (i in 0 until toc.trackCount()) {
                val t = if (i < titles.size) titles[i] else null
                if (t.isNullOrBlank() && activeReport.get() != null) {
                    missing("MusicBrainz", "第 ${toc.getTrack(i).number} 首曲目标签")
                    meta.trackTitles.add(null)
                } else meta.trackTitles.add(if (t != null && jtrim(t).isNotEmpty()) jtrim(t) else "Track " + toc.getTrack(i).number)
            }
            return MbResult(meta, mbid)
        } catch (e: Exception) {
            throw MetadataParseException("MusicBrainz 响应解析失败: ${e.message}", e)
        }
    }

    private fun metaFile(discId: String) = File(cacheDir, "$discId.meta")
    private fun coverFile(discId: String) = File(cacheDir, "$discId.cover")

    private fun loadCache(discId: String): AlbumMeta? {
        val f = metaFile(discId)
        if (!f.isFile) return null
        var r: BufferedReader? = null
        try {
            r = BufferedReader(InputStreamReader(FileInputStream(f), "UTF-8"))
            val meta = AlbumMeta()
            var first = r.readLine()
            if (CACHE_MAGIC == first || "#open2352-meta-v2" == first) {
                val hasDisc = CACHE_MAGIC == first
                val source = dec(r.readLine())
                meta.source = if (source.isEmpty()) null else source
                if (hasDisc) {
                    val savedDisc = dec(r.readLine())
                    // Migrate the combined number/total emitted by the earlier metadata build.
                    meta.disc = (if (savedDisc.matches(Regex("[0-9]+/[0-9]+")))
                        savedDisc.substringBefore('/') else savedDisc).ifEmpty { null }
                }
                first = r.readLine()
            }
            fun required(line: String?): String {
                if (line == null && activeReport.get() != null) throw EOFException("Truncated metadata cache: $discId")
                return dec(line)
            }
            meta.album = required(first)
            meta.artist = required(r.readLine())
            meta.year = required(r.readLine())
            meta.genre = required(r.readLine())
            while (true) {
                val line = r.readLine() ?: break
                meta.trackTitles.add(dec(line))
            }
            val cover = coverFile(discId)
            if (cover.isFile) meta.coverArt = readFile(cover)
            return meta
        } catch (e: Exception) {
            recordFailure("disk cache", "缓存读取", e, true)
            Log.w(TAG, "缓存读取失败，按未命中处理: " + e.message)
            return null
        } finally { closeQuietly(r) }
    }

    private fun saveCache(discId: String, meta: AlbumMeta) {
        var w: PrintWriter? = null
        try {
            w = PrintWriter(OutputStreamWriter(FileOutputStream(metaFile(discId)), "UTF-8"))
            w.println(CACHE_MAGIC)
            w.println(enc(meta.source))
            w.println(enc(meta.disc))
            w.println(enc(meta.album))
            w.println(enc(meta.artist))
            w.println(enc(meta.year))
            w.println(enc(meta.genre))
            for (t in meta.trackTitles) w.println(enc(t))
            w.flush()
            if (w.checkError()) throw IOException("Cache writer failed: ${metaFile(discId)}")
            val coverArt = meta.coverArt
            if (coverArt != null && coverArt.isNotEmpty()) {
                val out = FileOutputStream(coverFile(discId))
                try { out.write(coverArt) } finally { out.close() }
            }
        } catch (e: Exception) { recordFailure("disk cache", "缓存写入", e, true); Log.w(TAG, "缓存写入失败: " + e.message) }
        finally { w?.close() }
    }

    private fun postResult(cb: Callback, meta: AlbumMeta) { mainHandler.post { cb.onResult(meta) } }
    private fun postError(cb: Callback, message: String) { mainHandler.post { cb.onError(message) } }

    private class HttpStatusException(code: Int, url: String) : MetadataHttpException(code, url)

    companion object {
        private val activeReport = ThreadLocal<MetadataReport>()
        private fun recordFailure(source: String, stage: String, error: Throwable, cache: Boolean = false) {
            val failure = MetadataFailure.from(source, stage, error, cache)
            activeReport.get()?.failures?.add(if (error is GnudbException) failure.copy(code = error.status) else failure)
        }
        private fun missing(source: String, stage: String) {
            val failures = activeReport.get()?.failures ?: return
            if (failures.none { it.source == source && it.stage == stage && it.kind == FailureKind.MISSING })
                failures.add(MetadataFailure(source, stage, FailureKind.MISSING, "无此碟记录"))
        }
        private const val TAG = "Open2352.Meta"
        private const val TIMEOUT_MS = 10000
        private const val MAX_REDIRECTS = 5
        private const val USER_AGENT = "Open2352/1.0"
        private const val GNUDB_URL = "https://gnudb.gnudb.org/~cddb/cddb.cgi"
        private const val GNUDB_HELLO = "user+localhost+Open2352+1.0"
        private const val MB_DISCID_URL = "https://musicbrainz.org/ws/2/discid/"
        private const val CAA_FRONT_URL = "https://coverartarchive.org/release/"
        private const val CACHE_MAGIC = "#open2352-meta-v3"
        private const val SECTORS_PER_SECOND = 75
        private const val FRAME_OFFSET = 150

        // Preserve the platform trim range (<= U+0020) and regex split's trailing-empty removal.
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private fun jtrim(s: String): String = (s as java.lang.String).trim()
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private fun jsplit(s: String, regex: String): Array<String> = (s as java.lang.String).split(regex)

        @JvmStatic private fun joinFailures(failures: List<String>): String {
            val sb = StringBuilder()
            for (f in failures) { if (sb.isNotEmpty()) sb.append('；'); sb.append(f) }
            return sb.toString()
        }
        @JvmStatic private fun freedbDiscId(toc: Toc): String {
            var sum = 0
            for (i in 0 until toc.trackCount()) {
                var sec = (toc.getTrack(i).startLba + FRAME_OFFSET) / SECTORS_PER_SECOND
                while (sec > 0) { sum += sec % 10; sec /= 10 }
            }
            val id = ((sum % 255).toLong() shl 24) or ((totalSeconds(toc).toLong() and 0xFFFFFF) shl 8) or (toc.trackCount() and 0xFF).toLong()
            return String.format(Locale.US, "%08x", id)
        }
        @JvmStatic private fun totalSeconds(toc: Toc): Int {
            val first = if (toc.trackCount() > 0) toc.getTrack(0).startLba else 0
            return Math.max(0, toc.leadOutLba - first) / SECTORS_PER_SECOND
        }
        @JvmStatic @Throws(IOException::class) private fun gnudbCmd(cmd: String): String {
            val url = GNUDB_URL + "?cmd=" + cmd.replace(' ', '+') + "&hello=" + GNUDB_HELLO + "&proto=6"
            return String(httpGet(url), charset("ISO-8859-1"))
        }
        @JvmStatic private fun parseQueryResponse(resp: String?): Array<String>? {
            if (resp == null) return null
            val lines = jsplit(resp, "\r\n|\r|\n")
            if (lines.isEmpty()) return null
            val head = jsplit(jtrim(lines[0]), " ")
            if (head.isEmpty()) return null
            var matchLine: String? = null
            if ("200" == head[0] && head.size >= 3) matchLine = jtrim(lines[0]).substring(4)
            else if (("210" == head[0] || "211" == head[0]) && lines.size >= 2) matchLine = jtrim(lines[1])
            if (matchLine == null || "." == matchLine) return null
            val tok = jsplit(matchLine, " ")
            if (tok.size < 2) return null
            return arrayOf(tok[0], tok[1])
        }
        @JvmStatic private fun parseReadResponse(resp: String?): Map<String, String>? {
            if (resp == null) return null
            val lines = jsplit(resp, "\r\n|\r|\n")
            if (lines.isEmpty() || !jtrim(lines[0]).startsWith("210")) return null
            val fields = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (jtrim(line) == ".") break
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = jtrim(line.substring(0, eq))
                val value = line.substring(eq + 1)
                val prev = fields[key]
                fields[key] = if (prev == null) value else prev + value
            }
            return fields
        }
        @JvmStatic private fun metaFromCddb(fields: Map<String, String>, genre: String, toc: Toc): AlbumMeta {
            val meta = AlbumMeta()
            val dtitle = fields["DTITLE"]
            if (dtitle != null) {
                val sep = dtitle.indexOf(" / ")
                if (sep > 0) { meta.artist = jtrim(dtitle.substring(0, sep)); meta.album = jtrim(dtitle.substring(sep + 3)) }
                else { meta.artist = ""; meta.album = jtrim(dtitle) }
            } else { meta.artist = ""; meta.album = "" }
            val dyear = fields["DYEAR"]
            meta.year = if (dyear != null) jtrim(dyear) else ""
            val dgenre = fields["DGENRE"]
            meta.genre = if (dgenre != null && jtrim(dgenre).isNotEmpty()) jtrim(dgenre) else genre
            for (i in 0 until toc.trackCount()) {
                val t = fields["TTITLE$i"]
                meta.trackTitles.add(if (t != null && jtrim(t).isNotEmpty()) jtrim(t) else "Track " + toc.getTrack(i).number)
            }
            return meta
        }
        @JvmStatic private fun artistCredit(credit: JSONArray?): String {
            if (credit == null) return ""
            val sb = StringBuilder()
            for (i in 0 until credit.length()) {
                val c = credit.optJSONObject(i) ?: continue
                var name = c.optString("name", "")
                if (name.isEmpty()) name = c.optJSONObject("artist")?.optString("name", "") ?: ""
                sb.append(name)
                sb.append(c.optString("joinphrase", ""))
            }
            return jtrim(sb.toString())
        }
        @JvmStatic private fun mbTrackTitles(rel: JSONObject, trackCount: Int): List<String> =
            mbTrackTitles(rel, trackCount, null)

        @JvmStatic private fun mbTrackTitles(rel: JSONObject, trackCount: Int, discId: String?): List<String> {
            var fallback: List<String> = ArrayList()
            val media = rel.optJSONArray("media")
            if (media != null) for (i in 0 until media.length()) {
                val medium = media.optJSONObject(i) ?: continue
                if (discId != null) {
                    val discs = medium.optJSONArray("discs")
                    var matches = false
                    for (j in 0 until (discs?.length() ?: 0))
                        if (discs?.optJSONObject(j)?.optString("id") == discId) matches = true
                    if (!matches) continue
                }
                val tracks = medium.optJSONArray("tracks") ?: continue
                if (tracks.length() == 0) continue
                val titles = ArrayList<String>(tracks.length())
                for (j in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(j)
                    var title = track?.optString("title", "") ?: ""
                    if (title.isEmpty() && track != null) title = track.optJSONObject("recording")?.optString("title", "") ?: ""
                    titles.add(title)
                }
                if (titles.size == trackCount) return titles
                if (fallback.isEmpty()) fallback = titles
            }
            return fallback
        }
        @JvmStatic private fun musicBrainzDiscId(toc: Toc): String {
            val sb = StringBuilder(806)
            sb.append(hex(toc.firstTrack, 2)).append(hex(toc.lastTrack, 2)).append(hex(toc.leadOutLba + FRAME_OFFSET, 8))
            for (i in 1..99) sb.append(hex(if (i <= toc.trackCount()) toc.getTrack(i - 1).startLba + FRAME_OFFSET else 0, 8))
            val sha1: ByteArray
            try { sha1 = MessageDigest.getInstance("SHA-1").digest(sb.toString().toByteArray(charset("US-ASCII"))) }
            catch (e: NoSuchAlgorithmException) { throw IllegalStateException(e) }
            catch (e: UnsupportedEncodingException) { throw IllegalStateException(e) }
            return Base64.encodeToString(sha1, Base64.NO_WRAP).replace('+', '.').replace('/', '_').replace('=', '-')
        }
        @JvmStatic private fun hex(v: Int, width: Int): String {
            val s = Integer.toHexString(v).uppercase(Locale.US)
            val sb = StringBuilder(width)
            for (i in s.length until width) sb.append('0')
            return sb.append(s).toString()
        }
        @JvmStatic private fun fetchCover(mbid: String): ByteArray? {
            try {
                val body = httpGet(CAA_FRONT_URL + mbid + "/front-250")
                try {
                    CoverImage.decode(body) // Bounded full decode on the lookup worker, before cache/session mutation.
                } catch (e: IOException) {
                    throw MetadataParseException("封面响应无效：${e.message}", e)
                }
                return body
            } catch (e: Exception) {
                recordFailure("Cover Art Archive", "专辑封面", e)
                Log.w(TAG, "封面下载失败: " + reason(e)); return null
            }
        }
        @JvmStatic private fun enc(s: String?): String {
            try { return URLEncoder.encode(s ?: "", "UTF-8") }
            catch (e: UnsupportedEncodingException) { throw IllegalStateException(e) }
        }
        @JvmStatic private fun dec(s: String?): String {
            if (s == null) return ""
            try { return URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { return s }
        }
        @JvmStatic @Throws(IOException::class) private fun httpGet(url: String): ByteArray {
            var current = url
            var redirects = 0
            while (true) {
                val start = System.currentTimeMillis()
                val requestUrl = URL(current)
                // Cover redirects must never downgrade to cleartext. Other metadata
                // requests retain their existing transport behavior.
                val coverRequest = URL(url).host.equals("coverartarchive.org", ignoreCase = true)
                if (coverRequest && !requestUrl.protocol.equals("https", ignoreCase = true)) {
                    throw IOException("Refusing non-HTTPS cover redirect")
                }
                val conn = requestUrl.openConnection() as HttpURLConnection
                try {
                    if (coverRequest) CoverTls.configure(conn, android.os.Build.VERSION.SDK_INT)
                    conn.connectTimeout = TIMEOUT_MS
                    conn.readTimeout = TIMEOUT_MS
                    conn.setRequestProperty("User-Agent", USER_AGENT)
                    if (activeReport.get()?.bypassCache == true) {
                        conn.useCaches = false
                        conn.setRequestProperty("Cache-Control", "no-cache")
                    }
                    conn.instanceFollowRedirects = false
                    val code = conn.responseCode
                    val elapsed = System.currentTimeMillis() - start
                    activeReport.get()?.events?.add("GET $current -> HTTP $code (${elapsed}ms)")
                    Log.d(TAG, "GET $current -> HTTP $code (${elapsed}ms)")
                    if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                        val location = conn.getHeaderField("Location")
                        if (location == null || redirects >= MAX_REDIRECTS) throw HttpStatusException(code, current)
                        current = URL(URL(current), location).toString()
                        Log.d(TAG, "redirect -> $current")
                        redirects++
                        continue
                    }
                    val input = if (code >= 200 && code < 300) conn.inputStream else conn.errorStream
                    val body = if (input != null) readAll(input) else ByteArray(0)
                    if (code < 200 || code >= 300) throw HttpStatusException(code, current)
                    return body
                } finally { conn.disconnect() }
            }
        }
        @JvmStatic @Throws(IOException::class) private fun readAll(input: InputStream): ByteArray {
            try {
                val out = ByteArrayOutputStream(8192)
                val buf = ByteArray(8192)
                while (true) { val n = input.read(buf); if (n == -1) break; out.write(buf, 0, n) }
                return out.toByteArray()
            } finally { closeQuietly(input) }
        }
        @JvmStatic @Throws(IOException::class) private fun readFile(f: File): ByteArray {
            val input = FileInputStream(f)
            try { return readAll(input) } finally { closeQuietly(input) }
        }
        @JvmStatic private fun closeQuietly(c: Closeable?) { if (c != null) try { c.close() } catch (ignored: IOException) { } }
        @JvmStatic private fun reason(e: Throwable): String = if (e is HttpStatusException) "HTTP " + e.code else e.message ?: e.javaClass.simpleName
    }
}

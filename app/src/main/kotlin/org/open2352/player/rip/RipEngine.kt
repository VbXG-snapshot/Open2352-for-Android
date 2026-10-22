package org.open2352.player.rip

import android.content.ContentResolver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.meta.CoverImage
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.Toc
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/** Sequential raw-CD ripping; the caller owns the drive and stops playback first. */
open class RipEngine(drive: Drive?, toc: Toc?, private val meta: AlbumMeta?, outDir: File?, l: Listener?) {
    interface Listener {
        fun onTrackStart(index: Int, total: Int)
        fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int)
        fun onTrackDone(index: Int, outFile: File?, ok: Boolean, error: String?)
        fun onAllDone(okCount: Int, failCount: Int)
        fun onWarning(message: String?) {}
        fun onTrackQuality(index: Int, report: org.open2352.player.rip.secure.TrackQualityReport) {}
        /** Independent post-publication evidence; never modifies the local quality report. */
        fun onTrackExternalVerification(index: Int, result: org.open2352.player.rip.secure.ExternalVerificationResult) {}
        fun onTrackRecovery(index: Int, recovering: Boolean) {}
        /** Installed snapshot invalidation, including reset/unknown UA; not a removal assertion. */
        fun onMediaInvalidated() {}
        fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) {
            onTrackDone(index, output?.legacyFile, ok, error)
        }
        /** Job precondition failed before any selected track or PCM I/O. Not success/cancellation. */
        fun onBlocked(report: org.open2352.player.rip.secure.TrackQualityReport) {}
        fun onJobResult(result: RipJobResult) {}
        fun onTerminated(summary: RipSummary) {}
        fun onFinished(summary: RipSummary) { onAllDone(summary.succeeded, summary.failed) }
    }

    private val drive: Drive
    private val toc: Toc
    private val outDir: File
    private val listener: Listener
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var cancelled = false
    private var thread: Thread? = null
    private var trackFilter: IntArray? = null
    private var ripSpeedX = RIP_SPEED_X
    private var format = FORMAT_WAV
    private var compressLevel = 5
    private var ripCover: CoverImage? = null
    private var coverResolver: ContentResolver? = null
    private var coverTree: Uri? = null
    private val commitGate = RipCommitGate()
    private var outputJob: RipOutputJob? = null
    private var secureReaderFactory: ((Int, Int) -> org.open2352.player.rip.secure.SecureTrackReader)? = null
    @Volatile private var activeSecureReader: org.open2352.player.rip.secure.SecureTrackReader? = null
    private val evidenceBegin = toc?.tracks?.minOf { it.startLba } ?: 0
    private val evidenceEnd = maxOf(evidenceBegin + 1, toc?.tracks?.maxOf { it.endLba } ?: 1)
    private val evidenceWidth = maxOf(1L, (evidenceEnd.toLong() - evidenceBegin + 7) / 8).also {
        require(it in 1..125_000) { "Task evidence range exceeds bounded bitmap cap" }
    }.toInt()
    private val evidenceBytes by lazy(LazyThreadSafetyMode.NONE) { ByteArray(evidenceWidth * 2) }
    private fun observe(lba: Int) {
        require(lba in evidenceBegin until evidenceEnd)
        val index = lba - evidenceBegin
        evidenceBytes[index / 8] = (evidenceBytes[index / 8].toInt() or (1 shl (index % 8))).toByte()
    }
    private fun correct(lba: Int) {
        observe(lba)
        val index = lba - evidenceBegin
        evidenceBytes[evidenceWidth + index / 8] = (evidenceBytes[evidenceWidth + index / 8].toInt() or (1 shl (index % 8))).toByte()
    }
    private var completedSelection = false
    private fun jobEvidence(snapshot: Boolean = false) = org.open2352.player.rip.secure.AudioErrorEvidence.compact(
        evidenceBegin, evidenceEnd, if (snapshot) evidenceBytes.copyOf() else evidenceBytes)
    private var taskBudget: org.open2352.player.rip.secure.NativeTaskBudget? = null
    open fun setTaskBudget(budget: org.open2352.player.rip.secure.NativeTaskBudget) { check(!running); taskBudget = budget }
    fun isCancelled(): Boolean = cancelled
    var cacheProbeResult: org.open2352.player.rip.secure.LocalCacheProbeResult? = null
        private set
    /** Worker-only bounded diagnostic evidence; probe observations never become votes. */
    fun recordCacheProbe(result: org.open2352.player.rip.secure.LocalCacheProbeResult) {
        cacheProbeResult = result
        val selected = trackFilter?.toSet() ?: toc.tracks.indices.toSet()
        result.discrepancies.filter { it.trackIndex in selected }.forEach {
            val track = toc.getTrack(it.trackIndex)
            require(it.lba in track.startLba until track.endLba)
            observe(it.lba)
        }
    }
    private var securePreflight: (() -> org.open2352.player.rip.secure.TrackQualityReport?)? = null
    open fun setSecurePreflight(preflight: () -> org.open2352.player.rip.secure.TrackQualityReport?) {
        check(!running)
        securePreflight = preflight
    }
    private var extractionMode = org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency
    open fun setSecureReaderFactory(factory: (Int, Int) -> org.open2352.player.rip.secure.SecureTrackReader) {
        check(!running)
        secureReaderFactory = factory
    }
    private var publicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency
    open fun setPublicationPolicy(policy: org.open2352.player.rip.secure.PublicationPolicy) { check(!running); publicationPolicy = policy }
    open fun setExtractionMode(mode: org.open2352.player.rip.secure.ExtractionMode) {
        check(!running)
        extractionMode = mode
    }
    open fun setOutputJob(job: RipOutputJob) { outputJob = job }

    init {
        if (drive == null || toc == null || outDir == null || l == null) {
            throw IllegalArgumentException("drive/toc/outDir/listener 不能为 null")
        }
        this.drive = drive
        this.toc = toc
        this.outDir = outDir
        listener = l
    }

    open fun setCoverFolder(resolver: ContentResolver?, tree: Uri?) {
        coverResolver = resolver
        coverTree = tree
    }

    private fun prepareCover() {
        if (meta == null || meta.coverArt == null || meta.coverArt!!.isEmpty()) return
        try {
            ripCover = CoverImage.decode(meta.coverArt)
        } catch (e: IOException) {
            warn("封面读取失败，本次抓轨不包含封面")
            return
        } catch (e: RuntimeException) {
            warn("封面读取失败，本次抓轨不包含封面")
            return
        }
        if (coverTree != null && coverResolver != null) {
            try {
                CoverFolder.write(coverResolver, coverTree, outputJob?.albumIdentifier ?: outDir.name, ripCover!!.jpeg)
            } catch (e: IOException) {
                warn("cover.jpg 保存失败，请重新授权 Music/Open2352 文件夹")
            } catch (e: RuntimeException) {
                warn("cover.jpg 保存失败，请重新授权 Music/Open2352 文件夹")
            }
            return
        }
        if (outputJob != null && outputJob!!.legacyDirectory == null) return
        val file = File(outDir, "cover.jpg")
        try {
            FileOutputStream(file).use { it.write(ripCover!!.jpeg) }
        } catch (e: IOException) {
            if (file.exists() && !file.delete()) Log.w(TAG, "无法删除不完整的 cover.jpg")
            warn("cover.jpg 保存失败，音频仍会内嵌封面")
        }
    }

    private fun warn(message: String) {
        Log.w(TAG, message)
        mainHandler.post { listener.onWarning(message) }
    }

    @Synchronized open fun start() {
        if (running) return
        running = true
        cancelled = false
        thread = Thread(ripRunnable, "cd-rip")
        thread!!.start()
    }

    /** Cancel without interrupting an in-flight USB operation. */
    open fun cancel() {
        commitGate.cancel()
        cancelled = true
        activeSecureReader?.cancel()
        taskBudget?.cancel()
    }
    open fun isRunning(): Boolean = running
    open fun setTrackFilter(indexes: IntArray?) { check(!running); trackFilter = indexes?.copyOf() }
    open fun setRipSpeedX(speedX: Int) { ripSpeedX = speedX }
    open fun setFormat(format: String?) {
        val f = format?.uppercase(Locale.US) ?: FORMAT_WAV
        if (f != FORMAT_WAV && f != FORMAT_FLAC) throw IllegalArgumentException("不支持的抓轨格式: $format")
        this.format = f
    }
    open fun setCompressLevel(level: Int) { compressLevel = level }

    private interface TrackWriter {
        @Throws(IOException::class) fun write(data: ByteArray?)
        @Throws(IOException::class) fun close()
        fun abort()
    }

    @Throws(IOException::class)
    private fun newTrackWriter(outFile: File, title: String, index: Int, track: Toc.Track, trackSectors: Int): TrackWriter {
        val artist = trackArtist(index)
        val album = meta?.album
        if (FORMAT_FLAC == format) {
            val w = FlacWriter(outFile, title, artist, album, track.number)
            w.setCompressLevel(compressLevel)
            if (ripCover != null) w.setCover(ripCover!!.jpeg, ripCover!!.width, ripCover!!.height)
            if (meta != null) w.setExtra(meta.year, meta.genre, meta.comment)
            w.setTotalSamples(trackSectors * 588L)
            return object : TrackWriter {
                override fun write(data: ByteArray?) { w.write(data!!) }
                override fun close() { w.close() }
                override fun abort() { w.abort() }
            }
        }
        val w = WavWriter(outFile, title, artist, album, track.number)
        if (ripCover != null) w.setCover(ripCover!!.jpeg, ripCover!!.width, ripCover!!.height)
        if (meta != null) w.setExtra(meta.year, meta.genre, meta.comment)
        return object : TrackWriter {
            override fun write(data: ByteArray?) { w.write(data!!) }
            override fun close() { w.close() }
            override fun abort() { w.abort() }
        }
    }

    private val ripRunnable = Runnable { runRip() }

    private fun runRip() {
        var okCount = 0
        var failCount = 0
        try {
            taskBudget?.reserveEvidence(evidenceWidth.toLong() * 4)
            if (!commitGate.isCancelled() && (extractionMode == org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency ||
                (extractionMode == org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified && securePreflight != null))) {
                // Safe mode requires both explicit preflight approval and a secure reader.
                // An absent hook is not approval and can never authorize the legacy raw loop.
                val preflight = securePreflight
                val blocked = if (preflight == null) {
                    org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1)
                } else preflight.invoke() ?: if (secureReaderFactory == null) {
                    org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1)
                } else null
                if (blocked != null) {
                    val result = RipJobResult(jobEvidence(true), false, cacheProbeResult)
                    mainHandler.post { listener.onJobResult(result); if (!cancelled) listener.onBlocked(blocked) }
                    return
                }
            }
            if (extractionMode == org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified && secureReaderFactory == null) {
                val blocked = org.open2352.player.rip.secure.TrackQualityReport(2, 18, 0, 0, 1)
                mainHandler.post { if (!cancelled) listener.onBlocked(blocked) }
                return
            }
            try {
                when (drive.requestSpeed(ripSpeedX)) {
                    org.open2352.player.scsi.SpeedSetResult.Accepted -> Unit
                    is org.open2352.player.scsi.SpeedSetResult.Unsupported ->
                        warn("速度请求不支持；设备自行决定读速，请求未生效")
                    is org.open2352.player.scsi.SpeedSetResult.Failed ->
                        warn("速度请求失败；未确认生效，设备自行决定读速")
                }
            } catch (e: ScsiException) {
                // Typed requests propagate cancellation, invalidation and unsafe transport faults.
                cancel()
                if (e.invalidatesMediaSession()) mainHandler.post { listener.onMediaInvalidated() }
                mainHandler.post { listener.onWarning("速度设置终止：" + e.message) }
                postAllDone(0, 0)
                return
            }
            if (!outDir.isDirectory && !outDir.mkdirs()) Log.w(TAG, "输出目录不存在且创建失败: " + outDir.absolutePath)
            if (cancelled) {
                postAllDone(0, 0)
                return
            }
            prepareCover()
            val trackCount = toc.trackCount()
            val picks = trackFilter ?: allIndexes(trackCount)
            var totalSectors = 0L
            for (i in picks) {
                val t = toc.getTrack(i)
                totalSectors += maxOf(0, t.endLba - t.startLba)
            }
            var doneSectors = 0L
            var lastProgressMs = 0L
            for (i in picks) {
                if (commitGate.isCancelled()) break
                val track = toc.getTrack(i)
                val trackSectors = maxOf(0, track.endLba - track.startLba)
                postTrackStart(i, picks.size)
                val title = trackTitle(track, i)
                val outFile = outputJob?.trackFile(makeFileName(track, title, format)) ?: File(outDir, makeFileName(track, title, format))
                var output: RipTrackOutput? = null
                var error: String? = null
                var writer: TrackWriter? = null
                var trackReport: org.open2352.player.rip.secure.TrackQualityReport? = null
                try {
                    writer = newTrackWriter(outFile, title, i, track, trackSectors)
                    var lba = track.startLba
                    val secureFactory = secureReaderFactory
                    if (secureFactory != null) {
                        val reader = secureFactory(track.startLba, track.endLba)
                        activeSecureReader = reader
                        // Read/validation/recovery observations are not staged output progress.
                        // Only successfully accepted writer batches advance percentages.
                        reader.setProgressListener { _, recovering ->
                            if (!cancelled) mainHandler.post { if (!cancelled) listener.onTrackRecovery(i, recovering) }
                        }
                        if (cancelled) reader.cancel()
                        try {
                            var writtenSectors = 0L
                            val batches = org.open2352.player.rip.secure.WriterPcmBatches(track.startLba, track.endLba) { data ->
                                writer!!.write(data)
                                writtenSectors += data.size / 2352
                                val now = System.currentTimeMillis()
                                if (!cancelled && now - lastProgressMs >= PROGRESS_INTERVAL_MS) {
                                    lastProgressMs = now
                                    val trackPct = if (trackSectors > 0) (writtenSectors * 100 / trackSectors).toInt() else 0
                                    val totalPct = if (totalSectors > 0) ((doneSectors + writtenSectors) * 100 / totalSectors).toInt() else 0
                                    postTrackProgress(i, minOf(99, trackPct), minOf(99, totalPct))
                                }
                            }
                            val report = reader.extract(track.startLba, track.endLba, batches)
                            trackReport = report
                            for (location in report.audioErrors.observedLbas)
                                if (location in track.startLba until track.endLba) observe(location)
                            mainHandler.post { if (!cancelled) listener.onTrackQuality(i, report) }
                            if (!(if (extractionMode == org.open2352.player.rip.secure.ExtractionMode.FastReadOnly)
                                report.mayPublish(true) else report.mayPublish(publicationPolicy))) {
                                error = report.summary()
                                Log.w(TAG, "轨 ${track.number} extraction rejected: $error")
                            }
                            lba = track.endLba
                        } finally {
                            for (location in reader.interruptedEvidence().observedLbas)
                                if (location in track.startLba until track.endLba) observe(location)
                            activeSecureReader = null
                        }
                    }
                    while (lba < track.endLba) {
                        if (cancelled) { error = "已取消"; break }
                        val sectors = minOf(READ_SECTORS, track.endLba - lba)
                        val data = readWithRetry(lba, sectors)
                        writer.write(data)
                        lba += sectors
                        val now = System.currentTimeMillis()
                        if (now - lastProgressMs >= PROGRESS_INTERVAL_MS) {
                            lastProgressMs = now
                            val trackPct = if (trackSectors > 0) ((lba - track.startLba) * 100L / trackSectors).toInt() else 100
                            val totalPct = if (totalSectors > 0) ((doneSectors + lba - track.startLba) * 100L / totalSectors).toInt() else 0
                            postTrackProgress(i, minOf(99, trackPct), minOf(99, totalPct))
                        }
                    }
                    if (error == null) {
                        writer.close(); writer = null
                        output = outputJob?.publish(outFile, commitGate)
                            ?: if (outputJob == null) commitGate.commit { RipTrackOutput(null, outFile, outDir.absolutePath) } else null
                        if (output == null) { outFile.delete(); error = "已取消" }
                    }
                } catch (e: ScsiException) {
                    if (e.invalidatesMediaSession()) {
                        cancel()
                        mainHandler.post { listener.onMediaInvalidated() }
                    }
                    error = "读取失败: " + e.message
                    Log.w(TAG, "轨 " + track.number + " 读取失败", e)
                } catch (e: IOException) {
                    error = "写文件失败: " + e.message
                    Log.w(TAG, "轨 " + track.number + " 写文件失败", e)
                } catch (e: RuntimeException) {
                    // Preserve fatal read/encoder behavior; provider rejection is a track failure.
                    if (writer != null) throw e
                    error = "抓轨失败: " + e.message
                    Log.w(TAG, "轨 " + track.number + " 输出失败", e)
                } finally {
                    writer?.abort()
                }
                doneSectors += trackSectors
                if (error == null) {
                    trackReport?.audioErrors?.correctedLbas?.forEach {
                        if (it in track.startLba until track.endLba) correct(it)
                    }
                    // Optional future PCM/layout request is deliberately absent in this offline stage.
                    // Publication and correction credit have already been decided by local evidence.
                    val external = org.open2352.player.rip.secure.NotPerformedExternalVerifier.verify(null)
                    mainHandler.post { listener.onTrackExternalVerification(i, external) }
                    okCount++
                    val totalPercent = if (totalSectors > 0) (doneSectors * 100L / totalSectors).toInt() else 100
                    postTrackProgress(i, 100, if (failCount > 0) minOf(99, totalPercent) else totalPercent)
                    if (outputJob == null) postTrackDone(i, outFile, true, null)
                    else mainHandler.post { listener.onTrackPublished(i, output, true, null) }
                } else {
                    if (!commitGate.isCancelled()) failCount++
                    if (outputJob == null) postTrackDone(i, outFile, false, error)
                    else mainHandler.post { listener.onTrackPublished(i, null, false, error) }
                    if (cancelled) break
                }
                // Native reports are returned values, not ScsiExceptions. Do not reuse an
                // unsafe/stale session after transport loss, protocol failure or deadline
                // interruption (BOT may still have an in-flight command). Preserve the
                // failed track and incomplete job evidence, without claiming user cancellation.
                if (trackReport?.termination in listOf(5, 6, 8, 10, 11, 13, 17)) break
            }
            completedSelection = !commitGate.isCancelled() && okCount + failCount == picks.size
            val result = RipJobResult(jobEvidence(true), completedSelection, cacheProbeResult)
            mainHandler.post { listener.onJobResult(result) }
            postAllDone(okCount, failCount)
        } catch (t: Throwable) {
            Log.e(TAG, "抓轨线程异常终止", t)
            if (secureReaderFactory != null && !commitGate.isCancelled()) {
                val selected = trackFilter?.size ?: toc.trackCount()
                failCount = maxOf(failCount, selected - okCount)
                warn("Native extraction terminated exceptionally; unpublished tracks failed: " + t.message)
            }
            val failedResult = RipJobResult(jobEvidence(true), false, cacheProbeResult)
            mainHandler.post { listener.onJobResult(failedResult) }
            postAllDone(okCount, failCount)
        } finally {
            taskBudget?.workerFinished()
            try { outputJob?.close() } catch (t: Throwable) {
                Log.e(TAG, "Owned output cleanup deferred", t)
            }
            running = false
            val summary = summary(okCount, failCount)
            mainHandler.post { listener.onTerminated(summary) }
        }
    }

    @Throws(ScsiException::class)
    private fun readWithRetry(lba: Int, sectors: Int): ByteArray? = drive.readCd(lba, sectors)

    private fun trackTitle(track: Toc.Track, index: Int): String {
        var title: String? = null
        val titles: List<String?>? = meta?.trackTitles
        if (titles != null && index < titles.size) title = titles[index]
        if (title == null || title.trim { it <= ' ' }.isEmpty()) title = "Track " + track.number
        return title
    }

    private fun trackArtist(index: Int): String? {
        val artists: List<String?>? = meta?.trackArtists
        if (artists != null && index < artists.size) {
            val a = artists[index]
            if (a != null && a.trim { it <= ' ' }.isNotEmpty()) return a
        }
        return meta?.artist
    }

    private fun postTrackStart(index: Int, total: Int) { mainHandler.post { listener.onTrackStart(index, total) } }
    private fun postTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {
        mainHandler.post { if (!cancelled) listener.onTrackProgress(index, trackPercent, totalPercent) }
    }
    private fun postTrackDone(index: Int, outFile: File, ok: Boolean, error: String?) {
        mainHandler.post { listener.onTrackDone(index, outFile, ok, error) }
    }
    private fun postAllDone(okCount: Int, failCount: Int) {
        val summary = summary(okCount, failCount)
        mainHandler.post { listener.onFinished(summary) }
    }

    private fun summary(okCount: Int, failCount: Int): RipSummary {
        val cancelled = commitGate.isCancelled()
        val selected = trackFilter?.size ?: toc.trackCount()
        return RipSummary(okCount, failCount, cancelled,
            if (cancelled) maxOf(0, selected - okCount - failCount) else 0)
    }

    companion object {
        private const val TAG = "Open2352.RipEngine"
        const val FORMAT_WAV = "WAV"
        const val FORMAT_FLAC = "FLAC"
        private const val READ_SECTORS = 16
        private const val PROGRESS_INTERVAL_MS = 200L
        private const val RIP_SPEED_X = 16
        private const val MAX_TITLE_LEN = 100
        private fun allIndexes(n: Int): IntArray = IntArray(n) { it }
        private fun makeFileName(track: Toc.Track, title: String, format: String): String {
            var clean = sanitize(title)
            if (clean.isEmpty()) clean = "Track " + track.number
            val ext = if (FORMAT_FLAC == format) ".flac" else ".wav"
            return String.format(Locale.US, "%02d %s%s", track.number, clean, ext)
        }
        private fun sanitize(s: String?): String {
            if (s == null) return ""
            val sb = StringBuilder(s.length)
            for (c in s) sb.append(if ("\\/<>:\"|?*".indexOf(c) >= 0 || c < '\u0020') '_' else c)
            var r = sb.toString().trim { it <= ' ' }
            if (r.length > MAX_TITLE_LEN) r = r.substring(0, MAX_TITLE_LEN).trim { it <= ' ' }
            return r
        }
    }
}

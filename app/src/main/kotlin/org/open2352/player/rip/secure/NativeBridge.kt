// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** Loaded only by explicit native reader construction, never by replaceable reader types. */
object NativeBridge {
    init { System.loadLibrary("open2352_secure_jni") }
    external fun createPlayback(begin: Int, end: Int, generation: Long): Long
    external fun readPlayback(handle: Long, callbacks: Any, begin: Int, sectors: Int,
                              queued: Int, exhaustion: Long): Array<Any>
    external fun resetPlayback(handle: Long)
    /** Field diagnostics: native playback lines append to this session file. */
    external fun setDiagnosticFile(path: String)
    external fun probeCache(handle: Long, callbacks: NativeCallbackContract,
                            identity: LongArray, extents: IntArray): LongArray
    external fun extractV2(handle: Long, callbacks: NativeCallbackContract, begin: Int, end: Int,
        audioBegin: Int, audioEnd: Int, generation: Long, version: Int, policy: Int, fast: Boolean,
        identity: LongArray, evaluation: LongArray): Array<Any>
    external fun takeInterruptedEvidence(handle: Long, begin: Int, end: Int): ByteArray
    external fun reserveEvidence(handle: Long, bytes: Long)
    external fun create(): Long
    external fun cancel(handle: Long)
    external fun destroy(handle: Long)
    external fun strictUnknown(handle: Long, begin: Int, end: Int): LongArray
    external fun extract(handle: Long, callbacks: NativeCallbackContract, begin: Int, end: Int,
                         audioBegin: Int, audioEnd: Int, generation: Long, fast: Boolean,
                         identity: LongArray, evaluation: LongArray): LongArray
}

/** JVM signatures required by the JNI Backend's method lookup. */
interface NativeCallbackContract {
    fun setReadPhase(pass: Int)
    fun readOnce(lba: Int, sectors: Int, deadline: Long, cap: Long): ByteArray?
    fun errorCode(): Int
    /** Legacy direct callbacks dispatch on invocation; Drive callbacks override. */
    fun readDispatched(): Boolean = true
    fun append(begin: Int, pcm: ByteArray)
}

/** Synchronous callbacks stay on the native invocation's exclusive worker. */
class NativeReadCallbacks(private val boundary: DriveReadBoundary,
                          private val output: WriterPcmBatches?,
                          private val cancelled: () -> Boolean) : NativeCallbackContract {
    constructor(boundary: DriveReadBoundary, cancelled: () -> Boolean) : this(boundary, null, cancelled)
    private var error = 0
    private var dispatched = false
    private var failureListener: ((Int, Int, BoundaryReadResult) -> Unit)? = null
    fun setFailureListener(listener: (Int, Int, BoundaryReadResult) -> Unit) { failureListener = listener }
    private var progressListener: ((Int, Boolean) -> Unit)? = null
    private var highWaterLba = -1
    enum class ReadPhase { INITIAL, VALIDATION, SUSPECT_RECOVERY }
    private var phase = ReadPhase.INITIAL
    /** Native request pass is authoritative; address direction is never a cause. */
    override fun setReadPhase(pass: Int) {
        require(pass >= 0)
        phase = when (pass) { 0 -> ReadPhase.INITIAL; 1 -> ReadPhase.VALIDATION; else -> ReadPhase.SUSPECT_RECOVERY }
    }
    private var lastProgressMilliseconds = Long.MIN_VALUE
    fun setProgressListener(listener: (Int, Boolean) -> Unit) { progressListener = listener }
    override fun readOnce(lba: Int, sectors: Int, deadline: Long, cap: Long): ByteArray? {
        dispatched = false
        val result = boundary.readOnce(lba, sectors, deadline, cap, cancelled(), cancelled)
        dispatched = result.dispatched
        if (result.error != ReadBoundaryError.NONE) {
            try { failureListener?.invoke(lba, sectors, result) } catch (_: Throwable) { }
        }
        error = when (result.error) {
            ReadBoundaryError.NONE -> 0
            ReadBoundaryError.INVALID_RANGE -> 1
            ReadBoundaryError.SHORT_READ -> 3
            ReadBoundaryError.TIMEOUT -> 4
            ReadBoundaryError.TRANSPORT -> 5
            ReadBoundaryError.PROTOCOL -> 6
            ReadBoundaryError.MEDIUM -> 7
            ReadBoundaryError.UNIT_ATTENTION -> 8
            ReadBoundaryError.NO_MEDIA -> 10
            ReadBoundaryError.REMOVED -> 11
            ReadBoundaryError.CANCELLED -> 12
            ReadBoundaryError.DEADLINE -> 13
            ReadBoundaryError.MEMORY_LIMIT -> 16
            ReadBoundaryError.STALE_IDENTITY -> 17
        }
        if (output != null && !cancelled() && boundary.acceptsProgress()) {
            val now = boundary.progressTimeMilliseconds()
            val recovery = phase == ReadPhase.SUSPECT_RECOVERY || result.error == ReadBoundaryError.MEDIUM
            if (result.error == ReadBoundaryError.NONE) highWaterLba = maxOf(highWaterLba, lba + sectors)
            if (lastProgressMilliseconds == Long.MIN_VALUE || now - lastProgressMilliseconds >= 250) {
                lastProgressMilliseconds = now
                progressListener?.invoke(highWaterLba, recovery)
            }
        }
        return result.pcm
    }
    override fun errorCode(): Int = error
    override fun readDispatched(): Boolean = dispatched
    override fun append(begin: Int, pcm: ByteArray) { checkNotNull(output) { "Playback has no extraction sink" }.append(begin, pcm) }
}

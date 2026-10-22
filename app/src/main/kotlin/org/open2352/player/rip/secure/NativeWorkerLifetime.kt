// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** The worker alone installs/finishes; cancel is callable from another thread.
 * The lock covers only atomic native signaling/deletion, never native execution or USB.
 */
class NativeWorkerLifetime(private val signal: (Long) -> Unit,
                           private val release: (Long) -> Unit) {
    private var handle = 0L
    private var cancelled = false
    private var finished = false

    @Synchronized fun install(value: Long) {
        check(!finished && handle == 0L && value != 0L)
        handle = value
        if (cancelled) signal(value)
    }

    @Synchronized fun cancel() {
        if (cancelled || finished) return
        cancelled = true
        if (handle != 0L) signal(handle)
    }

    /** Must only be called after the synchronous JNI invocation has returned. */
    @Synchronized fun workerFinished() {
        if (finished) return
        finished = true
        val value = handle
        handle = 0
        if (value != 0L) release(value)
    }
}

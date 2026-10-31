// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.diag

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent field diagnostics for public testing: every process start gets a
 * session code (debug-xxxxxx); lines go to logcat and to files/diag/<code>.log so
 * testers can export them without adb. Native code appends to the same file.
 */
object DiagLog {
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024
    private const val KEEP_SESSIONS = 8
    private val lock = Any()
    @Volatile var sessionId: String = "debug-unset"; private set
    @Volatile private var file: File? = null
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) = synchronized(lock) {
        if (file != null) return
        val bytes = ByteArray(3).also { SecureRandom().nextBytes(it) }
        sessionId = "debug-" + bytes.joinToString("") { "%02x".format(it) }
        val dir = File(context.filesDir, "diag").apply { mkdirs() }
        dir.listFiles { f -> f.name.endsWith(".log") }?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_SESSIONS - 1)?.forEach { it.delete() }
        val target = File(dir, "$sessionId.log")
        file = target
        val pm = context.packageManager.getPackageInfo(context.packageName, 0)
        write("I", "Session", "start $sessionId app=${pm.versionName} " +
            "android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT} " +
            "device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
    }

    /** Session file for native lines; called by code that has already loaded the JNI library. */
    val filePath: String? get() = file?.absolutePath

    fun i(tag: String, message: String) { Log.i(tag, message); write("I", tag, message) }
    fun w(tag: String, message: String) { Log.w(tag, message); write("W", tag, message) }

    private fun write(level: String, tag: String, message: String) {
        val target = file ?: return
        val line = "${synchronized(stamp) { stamp.format(Date()) }} ${android.os.Process.myTid()} $level $tag: $message\n"
        synchronized(lock) {
            try {
                if (target.length() > MAX_FILE_BYTES) return
                FileOutputStream(target, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
            } catch (_: Throwable) { }
        }
    }

    /** All retained sessions, newest first, as one text bundle for export. */
    fun bundle(context: Context): String {
        val dir = File(context.filesDir, "diag")
        val files = dir.listFiles { f -> f.name.endsWith(".log") }?.sortedByDescending { it.lastModified() }.orEmpty()
        return buildString {
            append("Open2352 diagnostics; current session $sessionId\n")
            for (f in files) {
                append("\n===== ${f.name} =====\n")
                synchronized(lock) { append(try { f.readText(Charsets.UTF_8) } catch (e: Throwable) { "read failed: $e\n" }) }
            }
        }
    }
}

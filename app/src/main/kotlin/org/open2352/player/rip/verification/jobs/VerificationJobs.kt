// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.jobs

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.ctdb.CtdbDirectConsent
import org.open2352.player.rip.verification.ctdb.CtdbDirectWorkflow
import org.open2352.player.rip.verification.ctdb.CtdbVerdict
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class VerificationApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        VerificationJobs.recover(this)
    }
}

object VerificationJobs {
    private const val JOB = 2352
    internal val worker = Executors.newSingleThreadExecutor()
    private class Observer(val accepts: (String) -> Boolean, val deliver: (VerificationQueue.Entry, CtdbVerdict) -> Unit)
    private val observers = CopyOnWriteArraySet<Observer>()
    @Volatile private var latest: String? = null

    /** Both callbacks are main-thread only. Closing and reopening even the same observer
     * must not transfer an already posted delivery to a new window. */
    internal fun observe(accepts: (String) -> Boolean = { true },
                         observer: (VerificationQueue.Entry, CtdbVerdict) -> Unit): Closeable {
        val subscription = Observer(accepts, observer)
        observers.add(subscription)
        return Closeable { observers.remove(subscription) }
    }

    fun enqueue(context: Context, jobId: String) {
        if (!VerificationQueue.validId(jobId)) return
        latest = jobId
        recover(context)
    }

    internal fun drain(owner: CtdbDirectConsent, cancellation: VerificationCancellation,
                       download: CtdbRecoveryDownload = CtdbRecoveryDownload()): Boolean {
        val workflow = CtdbDirectWorkflow(owner, download)
        return VerificationQueue(owner.root()).drainDirect(cancellation, workflow) { entry ->
            if (entry.id != latest) return@drainDirect
            // Snapshot subscriptions only. A live predicate may consult the Activity's service binding.
            val targets = observers.toTypedArray()
            if (targets.isEmpty()) return@drainDirect
            val state = workflow.read(entry.id) ?: return@drainDirect
            Handler(Looper.getMainLooper()).post {
                for (target in targets) {
                    if (latest != entry.id || target !in observers) continue
                    try {
                        if (target.accepts(entry.id)) target.deliver(entry, state)
                    } catch (_: Exception) {
                        // The report is already durable. A failed window cannot block another subscriber.
                        android.util.Log.w("VerificationJobs", "Could not present verification result")
                    }
                }
            }
        }
    }

    fun recover(context: Context) {
        val app = context.applicationContext
        worker.execute {
            val delay = try {
                VerificationQueue(app.noBackupFilesDir).nextDelay() ?: return@execute
            } catch (_: java.io.IOException) { 30_000L }
            val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val info = JobInfo.Builder(JOB, ComponentName(app, VerificationJobService::class.java))
                .setMinimumLatency(delay).setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
            // A rejected schedule leaves the checkpoint intact for the next application start.
            try { scheduler.schedule(info) } catch (_: IllegalStateException) { /* scheduler quota */ }
        }
    }

    fun history(context: Context) = VerificationQueue(context.noBackupFilesDir).history()
}

class VerificationJobService : JobService() {
    private var current: AtomicBoolean? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val cancelled = AtomicBoolean()
        current?.set(true)
        current = cancelled
        VerificationJobs.worker.execute {
            val retry = try {
                VerificationJobs.drain(CtdbDirectConsent.shared(this), VerificationCancellation(cancelled::get))
            } catch (_: CancellationException) { return@execute } catch (_: Exception) { true }
            Handler(Looper.getMainLooper()).post {
                if (current === cancelled) {
                    current = null
                    jobFinished(params, retry)
                    if (!retry) VerificationJobs.recover(this@VerificationJobService)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current?.set(true)
        current = null
        return true
    }
}

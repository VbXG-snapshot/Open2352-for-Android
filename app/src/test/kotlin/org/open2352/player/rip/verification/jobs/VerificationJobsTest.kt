// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.jobs

import android.app.job.JobScheduler
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationJobStore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 28, 37])
class VerificationJobsTest {
    @Test fun recoveryReclaimsAbandonedCaptureWithoutAnyCheckpoint() {
        val app = RuntimeEnvironment.getApplication()
        val dir = java.io.File(app.noBackupFilesDir, "verification-jobs/${java.util.UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        java.io.File(dir, "1.part").writeText("abandoned")
        VerificationJobs.recover(app)
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        assertFalse(dir.exists())
    }

    @Test fun recoverySchedulesOneServiceAndIgnoresStaleId() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app is VerificationApplication)
        val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        VerificationJobs.enqueue(app, "../invalid")
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(scheduler.allPendingJobs.isEmpty())
        val id = VerificationJobStore(app.noBackupFilesDir).begin(listOf(VerificationTrack(1, 0, 1, true))).use {
            it.beginTrack(1)
            it.write(ByteArray(2352))
            it.published("output", "quality")
            it.commit("metadata")
        }
        VerificationJobs.recover(app)
        VerificationJobs.enqueue(app, id)
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        assertEquals(VerificationJobService::class.java.name, scheduler.allPendingJobs.single().service.className)
        VerificationQueue(app.noBackupFilesDir).drain({ false }) { _, _ -> "report" }
        VerificationJobs.recover(app)
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(scheduler.allPendingJobs.single().minLatencyMillis in 1..86_400_000L)
    }
}

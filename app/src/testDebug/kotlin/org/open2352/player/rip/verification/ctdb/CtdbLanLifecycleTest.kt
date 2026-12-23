// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.Manifest
import android.content.DialogInterface
import android.os.Build
import android.os.Looper
import android.widget.CheckBox
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.ui.MainActivityFixture
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 24, 25, 29, 37], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Metadata::class, MainActivityFixture.Ripper::class,
    CtdbDirectSettingsCommitTest.Reveal::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CtdbLanLifecycleTest : MainActivityFixture() {
    private val app get() = RuntimeEnvironment.getApplication()
    private val root get() = app.noBackupFilesDir
    private val shared = CtdbDirectConsent::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val original = shared.get(null)
    private val sent = mutableListOf<OfflineHttps>()
    private var xml = directXml(directRecord(101, 70) + directRecord(102, 1))
    private val client = CtdbLanClient { url, _ -> OfflineHttps(url, bytes = xml.toByteArray(), headers = lanHeaders).also(sent::add) }
    private val inline = Executor { it.run() }
    private fun owner() = CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(client, inline), inline, { true })
    private val main get() = shadowOf(Looper.getMainLooper())

    @After fun resetOwner() { shared.set(null, original) }

    @Test fun consentIsOnlyADraftAndPermissionAloneCannotApplyIt() {
        val owner = owner()
        shared.set(null, owner)
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,26,1,2,0,16,1,0,0,0,0,0,0,16,2,0,0,0,1,44,0,16,-86,0,0,0,2,89))
        if (Build.VERSION.SDK_INT >= 37) {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(app).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        launch(true); bind(); main.idle()
        click(R.id.btn_rip); main.idleFor(500, TimeUnit.MILLISECONDS)
        val direct = activity.findViewById<CheckBox>(R.id.rip_ctdb_direct)
        assertFalse(direct.isChecked)
        direct.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        main.idle()
        assertTrue(direct.isChecked)
        assertNull(owner.access())
        assertTrue(sent.isEmpty())
        if (Build.VERSION.SDK_INT >= 37) {
            click(R.id.rip_apply); main.idle()
            assertNotNull(shadowOf(activity).lastRequestedPermission)
            assertNotNull(direct.error)
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            assertNull(owner.access())
            assertTrue(sent.isEmpty())
        }
        click(R.id.rip_apply); main.idleFor(500, TimeUnit.MILLISECONDS)
        assertNotNull(owner.access())
        assertFalse(owner.downloadEnabled)
        assertEquals(listOf("/lookup2.php"), sent.map { it.url.path })
        owner.commit(null)
        assertNull(owner().restore())
    }

    @Test fun partialReferenceCanMatchLocalPcmButNeverDeclareFullCoverageOrOfferRepair() {
        val owner = owner()
        owner.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(false, false), client.service))!!
        val pcm = java.util.Random(2352).let { random -> directDisc.tracks.associate { track ->
            track.number to ByteArray((track.endLbaExclusive - track.beginLba) * 2352).also(random::nextBytes)
        } }
        val sources = pcm.mapValues { (_, bytes) -> CompletedPcmAccess { bytes.inputStream() } }
        val crc = Ctdb.checksum(directDisc, sources, 6) { false }!!.toString(16).padStart(8, '0')
        xml = xml.replace("e4271471", crc)
        val queue = VerificationQueue(root)
        for (damaged in listOf(false, true)) {
            val id = VerificationJobStore(root).begin(directDisc.tracks).use { sink ->
                for ((number, bytes) in pcm) {
                    sink.beginTrack(number)
                    sink.write(if (damaged) bytes.copyOf().also { it[bytes.size / 2]++ } else bytes)
                    sink.published("original-$number.wav", "local")
                }
                val raw = "1:16:0|2:16:300|170:16:601"
                CtdbDirectStateV2.bind(root, sink, raw, owner.access()!!, CtdbQueryStatus.PENDING)
                sink.commit("v=1;generation=3;mode=SafeLocalConsistency;policy=AllowLocalConsistency;source=original;" +
                    "offset=unknown;ar=false;ctdb=true;failed=0;layout=$raw")
            }
            assertFalse(queue.drainDirect({ false }, CtdbDirectWorkflow(owner)))
            val state = requireNotNull(CtdbDirectWorkflow(owner()).read(id))
            val text = state.describe()
            assertEquals(if (damaged) CtdbVerdict.Status.PARTIAL_REFERENCE else CtdbVerdict.Status.MATCHED, state.status)
            assertTrue(state.candidates.isEmpty())
            for (part in listOf("局域网", "明文", "仅供参考", "s1-synthetic", ":23520", "置信度 70")) assertTrue(text, text.contains(part))
            for (part in listOf("/71", "整盘不匹配", "未收录", "校验通过", "可尝试修复")) assertFalse(text, text.contains(part))
            if (!damaged) assertTrue(text, text.contains("匹配偏移 +6"))
        }
        assertEquals(2, sent.size)
    }
}

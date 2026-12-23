// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.app.Activity
import android.content.DialogInterface
import android.widget.CheckBox
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.RevealsTest
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.overlay.CardHost
import org.open2352.player.ui.ripping.RipOptions
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 24, 25, 29, 37], shadows = [RevealsTest.RevealFactory::class])
class CtdbDirectConsentTest {
    private val root get() = RuntimeEnvironment.getApplication().noBackupFilesDir
    private val previous = CtdbLocalChoices(false, false)
    private val toc = Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
    private val layout = "1:16:0|170:16:32"
    private val pending = mutableListOf<Runnable>()
    private val requests = mutableListOf<String>()
    private fun consent(lookup: Boolean = true, download: Boolean = true, io: Executor = Executor { it.run() }) =
        CtdbDirectConsent({ root }, lookup, download, CtdbLookupRepository(offlineClient { url ->
            requests.add(url.toString()); OfflineHttps(url)
        }, Executor { pending.add(it) }), io, trustedSession = { true })

    @Test fun previousServiceGrantCannotAuthorizeNewLookupOrRestoreRetiredChoices() {
        File(root, "ctdb-direct-consent").writeDirectRecord("1;77;true;true;true")
        File(root, "ctdb-direct-active").writeDirectRecord("1;77")
        val owner = consent()
        assertNull(owner.restore())
        assertNull(owner.access())
        CtdbPrefetch(owner) { fail() }.media(toc, 7)
        assertTrue(pending.isEmpty() && requests.isEmpty())
    }

    @Test fun uriOnlyConsentAtTheExactSameOriginNeverAuthorizesMirror() {
        val hash = org.open2352.player.rip.verification.net.sha(fixtureService.toASCIIString())
        File(root, "ctdb-direct-consent").writeDirectRecord("2;77;$hash;false;true")
        File(root, "ctdb-direct-active").writeDirectRecord("2;77;$hash")
        val owner = mirrorOwner(root) { error("legacy consent") }
        assertNull(owner.restore())
        assertNull(owner.access())
    }

    @Test fun changedServiceCannotAcceptPriorDraftOrUseAnotherOwnersLiveGrant() {
        val first = consent()
        val draft = fixtureChoice(previous)
        val oldGrant = first.commit(draft)!!
        val replacement = java.net.URI("https://replacement.invalid/")
        val transport = CtdbDirectTransport(true, false, emptyMap(), 0, { 1000 }, {}, replacement,
            { replacement.resolve("fixture?toc=$it") }) { url -> OfflineHttps(url).also { requests += url.toString() } }
        val repository = CtdbLookupRepository(CtdbDirectClient(transport), Executor { it.run() })
        val other = CtdbDirectConsent({ root }, true, false, repository, Executor { it.run() })
        assertNull(other.restore())
        assertNull(other.commit(oldGrant))
        assertNull(other.commit(draft))
        failure(CtdbDirectException.Kind.NOT_AUTHORIZED) { repository.lookup(directDisc, first.access()!!) }
        assertTrue(requests.isEmpty())
    }

    @Test fun consentIsBoundToServiceAndNeverValidWithoutAnEndpoint() {
        val grant = consent().commit(fixtureChoice(previous))!!
        val records = listOf("ctdb-direct-consent", "ctdb-direct-active").map { File(root, it) }
        val fields = records.map { it.readDirectRecord()!! }
        assertTrue(fields.all { it.first() == "3" && it[1] == grant.revision.toString() })
        assertTrue(fields.all { it[2].matches(Regex("[0-9a-f]{64}")) })
        for ((file, values) in records.zip(fields)) {
            assertTrue(file.delete())
            file.writeDirectRecord(values.toMutableList().apply { this[2] = "1".repeat(64) }.joinToString(";"))
        }
        assertNull(consent().restore())
        val unconfigured = CtdbDirectConsent({ root }, true, true,
            unconfiguredRepository(),
            Executor { it.run() })
        assertFalse(unconfigured.enabled)
        assertNull(unconfigured.commit(fixtureChoice(previous)))
        assertNull(unconfigured.access())
        assertTrue(requests.isEmpty())
    }

    @Test fun persistsOnlyExplicitConsentOutsideBackupAndRevokesPriorAccess() {
        val enabled = consent()
        assertNull(enabled.restore())
        assertNull(enabled.access())
        val choice = enabled.commit(fixtureChoice(previous))!!
        val access = enabled.access()!!
        assertTrue(choice.revision > 0)
        assertEquals(choice, consent().restore())
        assertEquals(choice, enabled.commit(choice))
        assertSame(access, enabled.access())
        assertEquals(choice, consent(true, false).restore())
        for (denied in listOf(consent(false, true), consent(false, false))) {
            assertNull(denied.restore())
            assertNull(denied.commit(fixtureChoice(previous)))
            assertNull(denied.access())
        }
        var cancelled = false
        access.onRevoke { cancelled = true }
        enabled.commit(null)
        assertTrue(cancelled)
        assertNull(enabled.access())
        assertNull(consent().restore())
        assertNull(enabled.commit(choice)) // A recreated, stale card cannot grant fresh permission.
        val next = enabled.commit(fixtureChoice(previous))!!
        assertNotEquals(choice.revision, next.revision)
        assertThrows(CtdbDirectException::class.java) { access.checkActive() }
        File(root, "ctdb-direct-consent").writeText("corrupt")
        assertNull(consent().restore())
        assertTrue(requests.isEmpty())
    }

    @Test fun lookupOnlyPermitsExplicitConsentIndependentlyOfDownload() {
        assertEquals(CtdbLookupRepository().service != null, CtdbDirectConsent.available)
        for (lookup in listOf(false, true)) for (download in listOf(false, true)) {
            val owner = consent(lookup, download)
            val mode = "lookup=$lookup, download=$download"
            assertEquals(mode, lookup, owner.enabled)
            assertEquals(mode, lookup && download, owner.downloadEnabled)
            assertNull(owner.access())
            val events = CtdbPrefetch(owner) { fail("Revoked request delivered") }
            events.media(toc, 1)
            assertTrue(pending.isEmpty())
            val choice = owner.commit(fixtureChoice(previous))
            assertEquals(mode, lookup, choice != null)
            assertEquals(mode, lookup, owner.access() != null)
            assertEquals(choice, consent(lookup, download).restore())
            events.media(toc, 1)
            assertEquals(mode, if (lookup) 1 else 0, pending.size)
            owner.commit(null)
            assertNull(events.capture(choice))
            pending.forEach { it.run() }; pending.clear()
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun lookupOnlyPromptExplainsPrivacyAndDoesNotOfferDownloads() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Open2352)
        activity.setContentView(R.layout.activity_main)
        Fonts.init(activity)
        val host = CardHost(activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip))
        val settings = RipSettingsCard(activity, host, activity.findViewById(R.id.rip_scrim),
            activity.findViewById(R.id.rip_card), activity.findViewById(R.id.rip_menu),
            activity.findViewById(R.id.rip_menu_items), { AccentColors(-1, -1) }, { true },
            { fail() }, { fail() }, { fail() }, { fail() }, directService = mirrorDraft().service, directDownloadAvailable = false)
        settings.open(null)
        val direct = activity.findViewById<CheckBox>(R.id.rip_ctdb_direct)
        direct.performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val text = dialog.findViewById<TextView>(android.R.id.message).text
        val privacy = activity.findViewById<TextView>(R.id.rip_verification_privacy).text
        for (notice in listOf(privacy, text)) {
            assertTrue(notice.toString(), notice.contains(fixtureService.toASCIIString()))
            for (part in listOf("运营方", mirrorOperator, "协议 2", "只听歌", "光盘布局", "TOC", "客户端标识", "IP", "暂存", "不上传音频", "不提交", "关闭", "仅查询", "不下载恢复数据"))
                assertTrue("Missing $part: $notice", notice.contains(part))
            assertFalse(notice.contains("逐次确认"))
        }
        assertTrue(text.contains("当前光盘") && text.contains("每次插入"))
        assertFalse(direct.isChecked)
        dialog.cancel()
    }

    @Test fun promptRequiresConfirmationAndApplyAndRestoresAllFourLocalCombinations() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Open2352)
        activity.setContentView(R.layout.activity_main)
        Fonts.init(activity)
        val host = CardHost(activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip))
        var committed = RipOptions()
        val settings = RipSettingsCard(activity, host, activity.findViewById(R.id.rip_scrim),
            activity.findViewById(R.id.rip_card), activity.findViewById(R.id.rip_menu),
            activity.findViewById(R.id.rip_menu_items), { AccentColors(-1, -1) }, { true },
            { committed = it }, {}, { fail() }, { fail() }, committedOptions = { committed }, directService = fixtureIdentity,
            directDownloadAvailable = true)
        val direct = activity.findViewById<CheckBox>(R.id.rip_ctdb_direct)
        val master = activity.findViewById<CheckBox>(R.id.rip_verification)
        val local = activity.findViewById<CheckBox>(R.id.rip_ctdb)
        fun prompt(approve: Boolean) {
            direct.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val text = dialog.findViewById<TextView>(android.R.id.message).text
            for (part in listOf("当前光盘", "每次插入", "只听歌", "光盘布局", "客户端标识", "IP", "暂存", "不上传音频", "不提交", "逐次确认"))
                assertTrue("Missing $part", text.contains(part))
            dialog.getButton(if (approve) DialogInterface.BUTTON_POSITIVE else DialogInterface.BUTTON_NEGATIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        for (verify in listOf(false, true)) for (ctdb in listOf(false, true)) {
            val original = RipOptions(verificationEnabled = verify, ctdbEnabled = ctdb)
            committed = original
            settings.open(null)
            prompt(false)
            assertFalse(direct.isChecked)
            assertEquals(original, settings.captureDraft())
            prompt(true)
            assertTrue(direct.isChecked && master.isChecked && local.isChecked)
            assertFalse(master.isEnabled || local.isEnabled)
            val draft = settings.captureDraft()!!
            settings.restoreDraft(draft, null)
            assertTrue(direct.isChecked)
            assertEquals(original, committed)
            activity.findViewById<TextView>(R.id.rip_back).performClick()
            settings.open(null)
            assertFalse(direct.isChecked)
            prompt(true)
            activity.findViewById<TextView>(R.id.rip_apply).performClick()
            assertNotNull(committed.ctdbDirect)
            settings.open(null)
            direct.performClick()
            assertEquals(original, settings.captureDraft())
            assertTrue(master.isEnabled)
        }
    }

    @Test fun prefetchIsAsyncDeduplicatedScopedToMediaAndNeverCreatesPcm() {
        val work = mutableListOf<Runnable>()
        fun drain() { while (work.isNotEmpty()) work.removeAt(0).run() }
        val direct = consent(io = Executor { work.add(it) })
        val results = mutableListOf<CtdbQueryStatus>()
        val events = CtdbPrefetch(direct) { results.add(it) }
        events.media(toc, 1); drain()
        assertTrue(pending.isEmpty())
        val choice = direct.commit(fixtureChoice(previous))!!
        events.media(toc, 1)
        assertTrue(pending.isEmpty())
        assertNull(direct.access())
        drain()
        events.media(toc, 1); drain()
        assertEquals(1, pending.size)
        assertNotNull(events.capture(choice))
        events.media(toc, 2); drain()
        assertEquals(2, pending.size)
        pending[0].run()
        assertTrue(requests.isEmpty() && results.isEmpty())
        pending[1].run()
        assertEquals(1, results.size)
        assertEquals(1, requests.size)
        assertFalse(File(root, "verification-jobs").exists())
        events.media(null, null); drain()
        events.media(toc, 3); drain()
        val access = direct.access()!!
        direct.commit(null)
        assertThrows(CtdbDirectException::class.java) { access.checkActive() }
        pending[2].run(); drain()
        assertEquals(1, results.size)
        assertEquals(1, requests.size)
        assertNull(events.capture(choice))
    }

    @Test fun untrustedSessionsMixedModeAndHiddenAudioNeverScheduleOrBind() {
        val direct = consent()
        val events = CtdbPrefetch(direct) { fail() }
        val choice = direct.commit(fixtureChoice(previous))!!
        for (disc in listOf(
            Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,1,0,16,-86,0,0,0,0,32)),
            Toc.parse(byteArrayOf(0,26,1,2,0,16,1,0,0,0,0,0,0,20,2,0,0,0,0,10,0,16,-86,0,0,0,0,32)),
            Toc.parse(byteArrayOf(0,26,1,2,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32)))) {
            events.media(disc, 1)
            assertNull(events.capture(choice))
        }
        val unknown = CtdbDirectConsent({ root }, true, true, direct.repository, Executor { it.run() }, { false })
        val untrusted = CtdbPrefetch(unknown) { fail() }
        unknown.restore()
        untrusted.media(toc, 1)
        assertNull(untrusted.capture(choice))
        assertTrue(pending.isEmpty() && requests.isEmpty())
    }

    @Test fun onlyNewBoundWholeDiscCheckpointsWithCurrentConsentAreEligible() {
        val direct = consent()
        val store = VerificationJobStore(root)
        val events = CtdbPrefetch(direct) { fail() }
        val choice = direct.commit(fixtureChoice(previous))!!
        events.media(toc, 1)
        val handoff = events.capture(choice)!!
        fun create(bind: Boolean, raw: String = layout): String = store.begin(toc.discSnapshot.layout!!.tracks).use { sink ->
            sink.beginTrack(1); sink.write(ByteArray(32 * 2352)); sink.published("one.wav", "original")
            if (bind) handoff.bind(sink, layout)
            sink.commit("v=1;generation=1;ar=false;ctdb=true;offset=unknown;mode=SafeLocalConsistency;" +
                "policy=AllowLocalConsistency;source=original;failed=0;layout=$raw")
        }
        fun access(id: String) = store.acquire(id)!!.use { direct.accessFor(it) }
        val old = create(false)
        val id = create(true)
        assertNull(access(old))
        assertSame(direct.access(), access(id))
        assertNull(access(create(true, "1:17:0|170:16:32")))
        fun file(key: String) = File(root, "verification-jobs/$key/ctdb-direct")
        file(id).copyTo(file(old))
        assertNull(access(old))
        val bytes = file(id).readBytes()
        val payload = bytes.toString(Charsets.UTF_8).substringBeforeLast(';')
        assertTrue(payload, payload.startsWith("2;$id;") && payload.split(';').size == 8)
        val v1 = "1;" + payload.substringAfter(';').split(';').take(5).joinToString(";")
        for (invalid in listOf(v1, "3" + payload.drop(1), payload.replace(";true;", ";false;"),
                payload.split(';').toMutableList().apply { this[5] = "UNKNOWN" }.joinToString(";"),
                payload.split(';').toMutableList().apply { this[6] = "a".repeat(64) }.joinToString(";"),
                payload.substringBeforeLast(';') + ";2",
                payload.substringBeforeLast(';') + ";UNKNOWN")) {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(invalid.toByteArray())
                .joinToString("") { "%02x".format(it) }
            file(id).writeText("$invalid;$hash")
            assertNull(access(id))
        }
        file(id).writeBytes(bytes.copyOf(8))
        assertNull(access(id))
        file(id).writeBytes(bytes)
        val restored = consent()
        assertEquals(choice, restored.restore())
        store.acquire(id)!!.use { assertNotNull(restored.accessFor(it)) }
        restored.commit(null)
        restored.commit(fixtureChoice(previous))
        store.acquire(id)!!.use { assertNull(restored.accessFor(it)) }
        assertTrue(requests.isEmpty())
    }
}

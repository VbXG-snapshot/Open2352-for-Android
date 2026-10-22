package org.open2352.player.ui

import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.Looper
import android.provider.DocumentsContract
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.AlbumMeta
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, DenyingResolver::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityOutputTest : MainActivityFixture() {
    private val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOpen2352")
    private val write = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    @Test @Config(sdk = [29, 37]) fun folderReturnAfterActivityStopPersistsGrantWithoutAutoStarting() {
        requestFolder()
        controller!!.pause().stop(); controller!!.start().resume()
        result(Activity.RESULT_OK, data(tree))
        assertEquals(tree.toString(), savedTree())
        assertEquals(0, ripStarts); assertNull(handedOutput); assertNull(handedDrive)
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun liveReadWriteResultRoutesToExactlyOneRipWithResolverAndTree() {
        requestFolder()
        result(Activity.RESULT_OK, data(tree))
        assertEquals(1, ripStarts)
        assertSame(activity.contentResolver, handedResolver)
        assertEquals(tree, handedTree)
        assertEquals(tree.toString(), savedTree())
        result(Activity.RESULT_OK, data(tree))
        assertEquals(1, ripStarts)
    }

    @Test fun cancellationAndWrongDirectoryAndReadOnlyNeverHandOff() {
        requestFolder()
        result(Activity.RESULT_CANCELED, null)
        assertEquals(0, ripStarts)
        assertNull(savedTree())

        click(R.id.btn_play)
        consumeFolderLaunch()
        val wrong = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOther")
        result(Activity.RESULT_OK, data(wrong))
        assertEquals(0, ripStarts)
        assertNull(savedTree())
        assertEquals(activity.getString(R.string.cover_folder_invalid), text(R.id.toast))

        click(R.id.btn_play)
        consumeFolderLaunch()
        result(Activity.RESULT_OK, data(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION))
        assertEquals(0, ripStarts)
        assertNull(savedTree())
        assertEquals(activity.getString(R.string.cover_folder_cancelled), text(R.id.toast))
        assertTrue(activity.contentResolver.persistedUriPermissions.isEmpty())
        click(R.id.btn_play)
        consumeFolderLaunch()
        assertEquals(0, ripStarts)
    }

    @Test fun persistenceSecurityExceptionBlocksSaveAndContinuation() {
        requestFolder()
        DenyingResolver.deny = true
        try {
            result(Activity.RESULT_OK, data(tree))
        } finally {
            DenyingResolver.deny = false
        }
        assertNull(savedTree())
        assertEquals(0, ripStarts)
        assertEquals(activity.getString(R.string.cover_folder_cancelled), text(R.id.toast))
    }

    @Test fun revokedWritePermissionRequestsAgainBeforeAnySecondHandoff() {
        requestFolder()
        result(Activity.RESULT_OK, data(tree))
        assertEquals(1, ripStarts)
        handedListener!!.onAllDone(1, 0)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        activity.contentResolver.releasePersistableUriPermission(tree, write)
        click(R.id.btn_rip)
        settle()
        click(R.id.btn_play)
        consumeFolderLaunch()
        assertEquals(1, ripStarts)
        result(Activity.RESULT_OK, data(tree))
        assertEquals(2, ripStarts)
        assertEquals(tree, handedTree)
    }

    @Test fun stoppedRipModePersistsGrantWithoutStarting() {
        requestFolder()
        click(R.id.btn_stop)
        result(Activity.RESULT_OK, data(tree))
        assertEquals(tree.toString(), savedTree())
        assertEquals(0, ripStarts)
    }

    @Test fun absentDiscPersistsGrantWithoutStarting() {
        requestFolder()
        service.onState(CdPlayer.STATE_NO_DISC)
        result(Activity.RESULT_OK, data(tree))
        assertEquals(tree.toString(), savedTree())
        assertEquals(0, ripStarts)
    }

    @Test fun changedDiscPersistsGrantWithoutStarting() {
        requestFolder()
        toc = disc()
        service.onTrackList(toc)
        result(Activity.RESULT_OK, data(tree))
        assertEquals(tree.toString(), savedTree())
        assertEquals(0, ripStarts)
    }

    private fun requestFolder() {
        DenyingResolver.deny = false
        org.open2352.player.rip.StorageProviderFixture.register()
        launch(true)
        bind()
        callbacks[0].onResult(AlbumMeta.empty(toc).also {
            it.album = "Covered disc"
            it.coverArt = byteArrayOf(1)
        })
        click(R.id.btn_rip)
        settle()
        click(R.id.btn_play)
        consumeFolderLaunch()
        assertEquals(0, ripStarts)
    }

    private fun consumeFolderLaunch() {
        val launched = Shadows.shadowOf(activity).nextStartedActivityForResult
        assertNotNull(launched)
        assertEquals(1003, launched.requestCode)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launched.intent.action)
        assertEquals(write or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION, launched.intent.flags)
        assertEquals(
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music/Open2352"),
            launched.intent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI)
        )
    }

    private fun result(code: Int, intent: Intent?) {
        MainActivity::class.java.getDeclaredMethod(
            "onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java
        ).apply { isAccessible = true }.invoke(activity, 1003, code, intent)
        awaitHandoff()
    }

    private fun data(uri: Uri, flags: Int = write) = Intent().setData(uri).addFlags(flags)
    private fun savedTree() = activity.getSharedPreferences("open2352", Context.MODE_PRIVATE)
        .getString("cover_tree", null)
    private fun settle() = Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
}

/** Replace only the platform persistence denial; successful grants retain Robolectric's real behavior. */
@Implements(ContentResolver::class)
class DenyingResolver : org.robolectric.shadows.ShadowContentResolver() {
    companion object {
        var deny = false
    }

    @Implementation
    public override fun takePersistableUriPermission(uri: Uri, flags: Int) {
        if (deny) throw SecurityException("provider rejected persistence")
        super.takePersistableUriPermission(uri, flags)
    }
}

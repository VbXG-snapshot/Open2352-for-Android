package org.open2352.player.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BatteryExemptionRequestTest : MainActivityFixture() {
    private fun settle() {
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1, java.util.concurrent.TimeUnit.SECONDS)
        awaitHandoff()
    }
    private fun openSettings() { click(R.id.btn_rip); settle() }
    private fun prepare() {
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings()
    }
    private fun exemption(value: Boolean) {
        val power = activity.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(power).setIgnoringBatteryOptimizations(activity.packageName, value)
    }
    private fun request(): Int {
        exemption(false)
        click(R.id.rip_confirm); settle()
        val request = Shadows.shadowOf(activity).nextStartedActivityForResult
        assertNotNull("Rip confirmation must offer Android's native request", request)
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, request.intent.action)
        assertEquals(Uri.parse("package:${activity.packageName}"), request.intent.data)
        assertEquals(0, ripStarts)
        val borrowed = PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }
        assertNull(borrowed.get(service))
        return request.requestCode
    }
    private fun result(code: Int, result: Int = Activity.RESULT_CANCELED) {
        MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java).apply { isAccessible = true }
            .invoke(activity, code, result, null)
        settle()
    }
    @Test fun denialContinuesOnceWithoutTrustingResultOkOrLooping() {
        prepare()
        val code = request()
        result(code, Activity.RESULT_OK)
        assertEquals(1, ripStarts)
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("息屏"))
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
        result(code)
        assertEquals(1, ripStarts)
    }
    @Test fun actualExemptionOnReturnStartsWithoutWarningDespiteCancelledResult() {
        prepare()
        val code = request()
        exemption(true); result(code)
        assertEquals(1, ripStarts)
        assertFalse(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("息屏"))
    }
    @Test fun stoppedRequestWaitsForResumeThenContinuesOnce() {
        prepare()
        val code = request()
        controller!!.pause().stop()
        result(code)
        assertEquals(0, ripStarts)
        controller!!.start().resume(); settle()
        assertEquals(1, ripStarts)
        controller!!.pause().resume(); settle()
        assertEquals(1, ripStarts)
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
    }
    @Test fun pausedRequestWaitsForResume() {
        prepare()
        val code = request()
        controller!!.pause()
        result(code)
        assertEquals(0, ripStarts)
        controller!!.resume(); settle()
        assertEquals(1, ripStarts)
    }
    @Test fun cancellationDoesNotResumeAndNextExplicitConfirmationCanPrompt() {
        prepare()
        val code = request()
        click(R.id.btn_stop); settle()
        result(code)
        assertEquals(0, ripStarts)
        openSettings()
        request()
    }
    @Test fun repeatedBeginWhileDialogPendingDoesNotPromptOrStartAgain() {
        prepare()
        val code = request()
        click(R.id.btn_play); settle()
        assertEquals(0, ripStarts)
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
        result(code)
        assertEquals(1, ripStarts)
    }
    @Test fun destroyedActivityIgnoresResult() {
        prepare()
        val code = request()
        destroy()
        result(code)
        assertEquals(0, ripStarts)
    }
    @Test fun detachedDiscDoesNotResume() {
        prepare()
        val code = request()
        detach(device)
        result(code)
        assertEquals(0, ripStarts)
    }
    @Test fun replacedDiscDoesNotResume() {
        prepare()
        val code = request()
        toc = disc()
        result(code)
        assertEquals(0, ripStarts)
    }
    @Test fun changedSelectionDoesNotResume() {
        prepare()
        val code = request()
        click(R.id.pick_all)
        result(code)
        assertEquals(0, ripStarts)
    }
    @Test fun recreationDiscardsPendingRequest() {
        prepare()
        val code = request()
        controller!!.recreate()
        activity = controller!!.get()
        settle(); result(code)
        assertEquals(0, ripStarts)
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
    }
    @Test @Config(sdk = [22]) fun preMarshmallowStartsWithoutPrompt() {
        prepare()
        click(R.id.rip_confirm); settle()
        assertEquals(1, ripStarts)
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
    }

    class MissingDialogActivity : MainActivity() {
        override fun startActivityForResult(intent: Intent, requestCode: Int) {
            if (intent.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                throw android.content.ActivityNotFoundException()
            super.startActivityForResult(intent, requestCode)
        }
    }
    class BlockedDialogActivity : MainActivity() {
        override fun startActivityForResult(intent: Intent, requestCode: Int) {
            if (intent.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                throw SecurityException()
            super.startActivityForResult(intent, requestCode)
        }
    }
    private fun unavailableDialog(type: Class<out MainActivity>) {
        devices.add(device); grant()
        val custom = Robolectric.buildActivity(type).create().start().resume()
        @Suppress("UNCHECKED_CAST")
        controller = custom as org.robolectric.android.controller.ActivityController<MainActivity>
        activity = custom.get(); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        exemption(false); openSettings(); click(R.id.rip_confirm); settle()
        assertEquals(1, ripStarts)
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("无法打开"))
        assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty().contains("息屏"))
    }
    @Test fun unavailableSystemDialogAllowsRipWithWarning() = unavailableDialog(MissingDialogActivity::class.java)
    @Test fun blockedSystemDialogAllowsRipWithWarning() = unavailableDialog(BlockedDialogActivity::class.java)
    @Test fun exemptDeviceBypassesPrompt() {
        prepare(); exemption(true)
        click(R.id.rip_confirm); settle()
        assertEquals(1, ripStarts)
        assertNull(Shadows.shadowOf(activity).nextStartedActivityForResult)
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
            activity.packageManager.checkPermission(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, activity.packageName))
    }
}

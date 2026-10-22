package org.open2352.player.ui

import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityLifecycleTest : MainActivityFixture() {
    // A missing listener clear must not let a destroyed Activity receive service events.
    @Test fun launchDestroyUnbindsWithoutReleasingServiceOwnedEngine() {
        launch(true); bind(); val engine = service.getPlayer()
        assertNotNull(engine); assertEquals(1, connects)
        val before = org.robolectric.shadows.ShadowToast.shownToastCount(); destroy()
        service.onError("after destruction")
        assertEquals(before, org.robolectric.shadows.ShadowToast.shownToastCount())
        assertSame(engine, service.getPlayer()); assertEquals(0, releases)
        serviceController!!.destroy(); assertEquals(1, releases); serviceController = null
    }
    @Test fun permissionBeforeBindingDefersConnectionUntilBinderArrives() {
        launch(true); assertNull(service.getPlayer()); assertEquals(0, connects)
        bind(); assertNotNull(service.getPlayer()); assertEquals(1, connects)
    }
    @Test fun permissionAfterBindingConnectsOnceAndRepeatedAttachReusesEngine() {
        launch(false); bind(); assertNull(service.getPlayer())
        attach(device); assertNull(service.getPlayer())
        grant(); permission(true); val engine = service.getPlayer()
        assertNotNull(engine); attach(device); permission(true)
        assertSame(engine, service.getPlayer()); assertEquals(1, connects); assertEquals(0, releases)
    }
    @Test fun deniedPermissionDoesNotConnectAndOnlyMatchingDetachReleases() {
        launch(false); bind(); attach(device); permission(false)
        assertNull(service.getPlayer())
        assertEquals(activity.getString(R.string.status_permission_denied),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        grant(); permission(true); val engine = service.getPlayer()
        detach(usb("unrelated")); assertSame(engine, service.getPlayer()); assertEquals(0, releases)
        detach(device); assertNull(service.getPlayer()); assertEquals(1, releases); assertEquals(0, list().adapter.count)
    }
    @Test fun recreationRetainsMetadataOnlyForIdenticalServiceTocAndReusesEngine() {
        launch(true); bind(); val original = toc; deliver(0, "Retained album")
        val engine = service.getPlayer(); val retained = activity.onRetainNonConfigurationInstance()
        assertNotNull(retained); destroy()
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
        assertEquals(1, callbacks.size); bind()
        assertSame(engine, service.getPlayer()); assertSame(original, toc)
        assertEquals("Retained album", text(R.id.app_title)); assertEquals(1, callbacks.size)
        assertEquals(1, connects); assertEquals(0, releases)
    }
    @Test fun equalButDifferentTocOnRecreationRejectsRetainedAlbum() {
        launch(true); bind(); deliver(0, "Old album")
        val retained = activity.onRetainNonConfigurationInstance(); destroy(); toc = disc()
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get(); bind()
        assertEquals(2, callbacks.size); assertNotEquals("Old album", text(R.id.app_title))
        deliver(1, "New album"); assertEquals("New album", text(R.id.app_title)); assertEquals(1, connects)
    }
    @Test fun pendingMetadataAndBoundSessionSurviveRecreationBeforeBinderRedelivery() {
        launch(true); bind()
        val application = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val connection = application.boundServiceConnections.single()
        val engine = service.getPlayer()
        val retained = activity.onRetainNonConfigurationInstance()
        destroy()
        assertTrue("Configuration gap must retain the application's binding", application.boundServiceConnections.contains(connection))
        deliver(0, "Completed in gap")
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
        assertEquals("Completed in gap", text(R.id.app_title))
        assertEquals(1, list().adapter.count)
        assertSame(engine, service.getPlayer())
        assertSame(connection, application.boundServiceConnections.single())
        assertEquals(1, callbacks.size)
        assertEquals(1, connects)
    }

    @Test fun metadataFailureInRecreationGapIsDeliveredOnceToNewActivity() {
        launch(true); bind()
        val retained = activity.onRetainNonConfigurationInstance(); destroy()
        callbacks[0].onError("timeout original")
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        assertTrue(org.robolectric.Shadows.shadowOf(dialog).message.toString().contains("timeout original"))
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(albumSession().pendingReport)
        controller!!.pause().stop().start().resume()
        assertFalse(dialog.isShowing)
    }
    @Test fun logExportOutcomeSurvivesRecreationGap() {
        launch(true); bind()
        val session = albumSession()
        val retained = activity.onRetainNonConfigurationInstance(); destroy()
        session.exportOutcome = "日志已保存到 Download/test.txt"
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
        assertNull("new activity must consume retained export outcome", session.exportOutcome)
    }
    @Test fun themeClickRequestsRecreationAndPersistsModeWithoutReleasingEngine() {
        launch(true); bind(); deliver(0, "Theme album")
        val engine = service.getPlayer(); val before = ThemeUtils.loadMode(activity); val previous = activity
        val settingsId = activity.resources.getIdentifier("btn_settings", "id", activity.packageName)
        assertNotEquals("Settings must have its own top-bar entry", 0, settingsId)
        click(settingsId)
        val selectorId = activity.resources.getIdentifier("settings_theme", "id", activity.packageName)
        val selector = activity.findViewById<android.view.View>(selectorId)
        assertNotNull("Settings must expose theme choices", selector)
        selector.performClick()
        val menu = activity.findViewById<android.view.View>(R.id.screen).findViewWithTag<android.widget.ScrollView>("settings-theme-menu")
        val items = menu.getChildAt(0) as android.widget.LinearLayout
        assertEquals(3, items.childCount)
        items.getChildAt(0).performClick()
        assertEquals("Close selector before requesting replacement Activity", android.view.View.GONE, menu.visibility)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        activity = controller!!.get(); bind()
        assertNotSame(previous, activity); assertEquals("Theme album", text(R.id.app_title)); assertEquals(1, callbacks.size)
        assertNotEquals(before, ThemeUtils.loadMode(activity)); assertNotNull(activity.onRetainNonConfigurationInstance())
        assertSame(engine, service.getPlayer()); assertEquals(0, releases)
        assertEquals(ThemeUtils.MODE_LIGHT, ThemeUtils.loadMode(activity))
        assertEquals(android.view.View.VISIBLE, activity.findViewById<android.view.View>(R.id.about_scrim).visibility)
        assertFalse("Title is no longer a settings gesture", activity.findViewById<android.view.View>(R.id.app_title).performLongClick())
    }

    @Test fun themeChoicesPersistWithoutDiscAndDoNotRecreateOnInitialSelection() {
        launch(false)
        val first = activity
        val settingsId = activity.resources.getIdentifier("btn_settings", "id", activity.packageName)
        assertNotEquals(0, settingsId)
        click(settingsId)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertSame(first, controller!!.get())
        for ((position, expected) in listOf(0 to ThemeUtils.MODE_LIGHT, 1 to ThemeUtils.MODE_DARK, 2 to ThemeUtils.MODE_AUTO)) {
            val selectorId = activity.resources.getIdentifier("settings_theme", "id", activity.packageName)
            activity.findViewById<android.view.View>(selectorId).performClick()
            val menu = activity.findViewById<android.view.View>(R.id.screen).findViewWithTag<android.widget.ScrollView>("settings-theme-menu")
            (menu.getChildAt(0) as android.widget.LinearLayout).getChildAt(position).performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            activity = controller!!.get()
            assertEquals(expected, ThemeUtils.loadMode(activity))
            assertEquals(listOf("亮色", "暗色", "跟随系统")[position],
                activity.findViewById<android.widget.TextView>(R.id.settings_theme_value).text.toString())
            assertEquals(android.view.View.VISIBLE, activity.findViewById<android.view.View>(R.id.about_scrim).visibility)
        }
    }

    @Test fun loopMovesToControlsAndSettingsFitsBeforeTrayOnPhoneAndFold() {
        launch(true); bind()
        val settingsId = activity.resources.getIdentifier("btn_settings", "id", activity.packageName)
        assertNotEquals("Missing settings button", 0, settingsId)
        val settings = activity.findViewById<android.view.View>(settingsId)
        val tray = activity.findViewById<android.view.View>(R.id.btn_tray)
        val title = activity.findViewById<MarqueeTextView>(R.id.app_title)
        val loop = activity.findViewById<android.view.View>(R.id.btn_loop)
        assertSame(activity.findViewById<android.view.View>(R.id.btn_edit_album).parent, loop.parent)
        assertSame(tray.parent, settings.parent)
        val root = activity.findViewById<android.view.View>(R.id.screen)
        for ((width, height) in listOf(400 to 800, 873 to 903, 990 to 640)) {
            repeat(3) {
                root.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
            }
            assertTrue(title.width > 0)
            assertTrue(title.right <= settings.left)
            assertTrue(settings.right <= tray.left)
        }
        val before = loop.contentDescription
        loop.performClick()
        assertNotEquals(before, loop.contentDescription)
    }
}

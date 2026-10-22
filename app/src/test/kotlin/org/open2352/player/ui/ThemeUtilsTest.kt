package org.open2352.player.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.ContextThemeWrapper
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ThemeUtilsTest {
    @Test fun preferenceKeysKeepStoredThemeContract() {
        assertEquals("open2352", ThemeUtils.PREFS)
        assertEquals("theme_mode", ThemeUtils.KEY_THEME)
    }
    @Test fun missingIllegalAndNullModesFallBackToAuto() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(ThemeUtils.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(ThemeUtils.MODE_AUTO, ThemeUtils.loadMode(context))
        ThemeUtils.saveMode(context, "sepia")
        assertEquals(ThemeUtils.MODE_AUTO, ThemeUtils.loadMode(context))
        ThemeUtils.saveMode(context, null)
        assertEquals(ThemeUtils.MODE_AUTO, ThemeUtils.loadMode(context))
    }
    @Test fun explicitModesRoundTripAndOverrideSystemNight() {
        val night = nightContext(true)
        ThemeUtils.saveMode(night, ThemeUtils.MODE_LIGHT)
        assertEquals(ThemeUtils.MODE_LIGHT, ThemeUtils.loadMode(night))
        assertTrue(ThemeUtils.isLight(night, ThemeUtils.MODE_LIGHT))
        val day = nightContext(false)
        ThemeUtils.saveMode(day, ThemeUtils.MODE_DARK)
        assertEquals(ThemeUtils.MODE_DARK, ThemeUtils.loadMode(day))
        assertFalse(ThemeUtils.isLight(day, ThemeUtils.MODE_DARK))
    }
    @Test fun autoAndNullFollowSystemNightMode() {
        val night = nightContext(true)
        assertFalse(ThemeUtils.isLight(night, ThemeUtils.MODE_AUTO)); assertFalse(ThemeUtils.isLight(night, null))
        val day = nightContext(false)
        assertTrue(ThemeUtils.isLight(day, ThemeUtils.MODE_AUTO)); assertTrue(ThemeUtils.isLight(day, null))
    }
    @Test fun missingThemeAttributeFallsBackToMagenta() {
        assertEquals(Color.MAGENTA, ThemeUtils.themeColor(RuntimeEnvironment.getApplication(), R.attr.cFg))
    }
    @Test fun themeAttributeResolvesFromAppliedStyle() {
        val dark = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Open2352)
        val light = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Open2352_Light)
        assertEquals(0xFFF3F2ED.toInt(), ThemeUtils.themeColor(dark, R.attr.cFg))
        assertEquals(0xFF192029.toInt(), ThemeUtils.themeColor(light, R.attr.cFg))
    }
    @Test fun dpUsesMathRoundOnBothSidesOfZero() {
        val context = RuntimeEnvironment.getApplication()
        context.resources.displayMetrics.density = 1f
        assertEquals(2, ThemeUtils.dp(context, 1.5f)); assertEquals(1, ThemeUtils.dp(context, 0.5f))
        assertEquals(0, ThemeUtils.dp(context, -0.5f)); assertEquals(-1, ThemeUtils.dp(context, -1.5f))
    }
    private fun nightContext(night: Boolean): Context {
        val configuration = Configuration(RuntimeEnvironment.getApplication().resources.configuration)
        configuration.uiMode = (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        return RuntimeEnvironment.getApplication().createConfigurationContext(configuration)
    }
}

package org.open2352.player.ui

import android.content.pm.ServiceInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 28, 35, 37])
class TargetUpgradeTest {
    // A stale packaged target or missing media service declaration breaks background playback eligibility.
    @Test fun packagedTargetAndMediaPlaybackContractRemainModernOnEveryRuntime() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(37, app.applicationInfo.targetSdkVersion)
        val service = app.packageManager.getServiceInfo(
            android.content.ComponentName(app, PlayerService::class.java), 0)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            // Playback uses mediaPlayback; service-owned ripping uses connectedDevice.
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
        }
        val declared = app.packageManager.getPackageInfo(app.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toList()
        assertTrue(declared.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
    }

    @Test fun launcherIconUsesAdaptiveIconOnModernRuntimesAndMipmapFallbackOnLegacy() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(org.open2352.player.R.mipmap.ic_launcher, app.applicationInfo.icon)
        @Suppress("DEPRECATION")
        assertEquals(0xFFE6E6E6.toInt(), app.resources.getColor(org.open2352.player.R.color.ic_launcher_background))

        val iconDrawable = app.resources.getDrawable(org.open2352.player.R.mipmap.ic_launcher, app.theme)
        val roundDrawable = app.resources.getDrawable(org.open2352.player.R.mipmap.ic_launcher_round, app.theme)
        assertNotNull(iconDrawable)
        assertNotNull(roundDrawable)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            assertTrue(iconDrawable is android.graphics.drawable.AdaptiveIconDrawable)
            assertTrue(roundDrawable is android.graphics.drawable.AdaptiveIconDrawable)
            val adaptive = iconDrawable as android.graphics.drawable.AdaptiveIconDrawable
            assertNotNull(adaptive.background)
            assertNotNull(adaptive.foreground)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                assertNotNull(adaptive.monochrome)
            }
        } else {
            val bmp = (iconDrawable as android.graphics.drawable.BitmapDrawable).bitmap
            val probeX = bmp.width / 10
            val probeY = bmp.height / 10
            assertEquals("Legacy ic_launcher bitmap must use a circular mask", 0, android.graphics.Color.alpha(bmp.getPixel(probeX, probeY)))
            val bubbleX = bmp.width / 3
            val bubbleY = bmp.height * 7 / 48
            assertEquals("Legacy ic_launcher bitmap must crop to the 72dp visible viewport so the thought bubble is full size",
                0xFFFFFFFF.toInt(), bmp.getPixel(bubbleX, bubbleY))
        }
    }
}

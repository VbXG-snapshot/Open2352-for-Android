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

    @Test @Config(sdk = [23, 29, 30, 31, 37]) fun backupExcludesOnlyRipStagingAcrossCloudAndDeviceTransfers() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.applicationInfo
        assertTrue(info.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val modern = android.os.Build.VERSION.SDK_INT >= 31
        // Robolectric's legacy PackageParser does not populate ApplicationInfo.dataExtractionRulesRes.
        // Read the linked resource ID from the packaged binary manifest itself.
        val field = if (modern) "dataExtractionRules" else "fullBackupContent"
        val resource = app.assets.openXmlResourceParser("AndroidManifest.xml").use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && xml.name == "application") {
                    return@use xml.getAttributeResourceValue("http://schemas.android.com/apk/res/android", field, 0)
                }
            }
            0
        }
        assertTrue("Missing $field backup rules", resource > 0)
        val rules = mutableListOf<String>()
        app.resources.getXml(resource).use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                rules += "${xml.depth}:${xml.name}"
                if (xml.name == "exclude") {
                    assertEquals("file", xml.getAttributeValue(null, "domain"))
                    assertEquals("rip-staging", xml.getAttributeValue(null, "path"))
                }
            }
        }
        assertEquals(if (modern) listOf("1:data-extraction-rules", "2:cloud-backup", "3:exclude",
            "2:device-transfer", "3:exclude") else listOf("1:full-backup-content", "2:exclude"), rules)
    }

    @Test @Config(sdk = [21, 22, 28, 35, 37]) fun verificationHasItsOwnProtectedJobAndNoBackupRoot() {
        val app = RuntimeEnvironment.getApplication()
        val job = app.packageManager.getServiceInfo(android.content.ComponentName(app,
            org.open2352.player.rip.verification.jobs.VerificationJobService::class.java), 0)
        assertEquals("android.permission.BIND_JOB_SERVICE", job.permission)
        if (android.os.Build.VERSION.SDK_INT >= 29) assertEquals(0, job.foregroundServiceType)
        // Robolectric can reuse a sandbox's process singleton across different application roots.
        val shared = org.open2352.player.rip.verification.ctdb.CtdbDirectConsent::class.java
            .getDeclaredField("instance").apply { isAccessible = true }
        val previous = shared.get(null)
        try {
            shared.set(null, null)
            val owner = org.open2352.player.rip.verification.ctdb.CtdbDirectConsent.shared(app)
            assertEquals(app.noBackupFilesDir.canonicalFile, owner.root().canonicalFile)
            assertNotEquals(app.filesDir.canonicalFile, owner.root().canonicalFile)
            assertFalse(owner.downloadEnabled)
            assertEquals(org.open2352.player.rip.verification.ctdb.CtdbDirectConsent.available, owner.enabled)
            assertEquals(owner.enabled, owner.repository.service != null)
            if (!org.open2352.player.BuildConfig.DEBUG) assertFalse(owner.enabled)
            assertNull(owner.restore())
            assertNull(owner.access())
        } finally { shared.set(null, previous) }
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

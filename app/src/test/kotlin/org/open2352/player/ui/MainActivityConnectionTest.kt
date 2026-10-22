package org.open2352.player.ui

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityConnectionTest : MainActivityFixture() {
    private fun connection() = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        .boundServiceConnections.last()

    @Test fun disconnectDropsCommandAccessButRebindReusesPlayback() {
        launch(true)
        bind()
        val engine = service.getPlayer()
        val connection = connection()
        connection.onServiceDisconnected(ComponentName(activity, PlayerService::class.java))
        click(R.id.btn_stop)
        assertEquals(0, stops)
        val before = text(R.id.toast)
        service.onError("listener survives service disconnect")
        assertEquals(before, text(R.id.toast))
        connection.onServiceConnected(ComponentName(activity, PlayerService::class.java), service.onBind(Intent()))
        click(R.id.btn_stop)
        assertEquals(1, stops)
        assertSame(engine, service.getPlayer())
        assertEquals(1, connects)
        assertEquals(0, releases)
    }

    @Test fun pendingDetachBeforeBindStillConnectsDetachedDeviceOnLateBind() {
        launch(true)
        val receiver = Shadows.shadowOf(RuntimeEnvironment.getApplication()).registeredReceivers.single {
            it.intentFilter.hasAction(UsbManager.ACTION_USB_DEVICE_DETACHED) &&
                it.intentFilter.hasAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }.broadcastReceiver
        receiver.onReceive(activity, Intent(UsbManager.ACTION_USB_DEVICE_DETACHED)
            .putExtra(UsbManager.EXTRA_DEVICE, device))
        assertEquals(activity.getString(R.string.status_device_detached), text(R.id.toast))
        assertNull(service.getPlayer())
        bind()
        assertNotNull(service.getPlayer())
        assertEquals(1, connects)
        assertEquals(1, list().adapter.count)
        assertEquals(0, releases)
    }

    @Test fun destroyBeforeBindUnbindsRegistrationAndRejectsLateBinder() {
        launch(true)
        val connection = connection()
        val before = text(R.id.toast)
        destroy()
        assertFalse(Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.contains(connection))
        connection.onServiceConnected(ComponentName(activity, PlayerService::class.java), service.onBind(Intent()))
        assertEquals(0, connects)
        assertNull(service.getPlayer())
        service.onError("late binder listener")
        assertEquals(before, text(R.id.toast))
        assertEquals(0, releases)
    }

    @Test fun destroyAfterDisconnectUnbindsRegistrationAndClearsFormerListener() {
        launch(true); bind()
        val connection = connection()
        connection.onServiceDisconnected(ComponentName(activity, PlayerService::class.java))
        val before = text(R.id.toast)
        destroy()
        assertFalse(Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.contains(connection))
        service.onError("disconnected then destroyed")
        connection.onServiceConnected(ComponentName(activity, PlayerService::class.java), service.onBind(Intent()))
        assertEquals(before, text(R.id.toast))
        assertNotNull(service.getPlayer())
        assertEquals(1, connects); assertEquals(0, releases)
    }

    @Test fun unrelatedAttachPreservesConnectedDeviceDetachIdentity() {
        launch(true)
        bind()
        val engine = service.getPlayer()
        val other = usb("other-drive")
        val manager = activity.getSystemService(Context.USB_SERVICE) as UsbManager
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(other, true)
        attach(other)
        detach(other)
        assertSame(engine, service.getPlayer())
        assertEquals(0, releases)
        detach(device)
        assertNull(service.getPlayer())
        assertEquals(1, releases)
        assertEquals(1, connects)
    }

    @Test @Config(sdk = [31, 33, 35, 37]) fun permissionCallbackCannotSubstituteAnotherGrantedDevice() {
        launch(false); bind()
        val other = usb("unrequested-drive")
        val manager = activity.getSystemService(Context.USB_SERVICE) as UsbManager
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(other, true)
        broadcast(Intent("org.open2352.player.action.USB_PERMISSION")
            .putExtra(UsbManager.EXTRA_DEVICE, other)
            .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
        assertEquals(0, connects)
        grant(); permission(true)
        assertEquals(1, connects)
    }

    @Test fun missingPermissionDeviceFallsBackToScanAndManagerPermission() {
        launch(false)
        bind()
        grant()
        broadcast(Intent("org.open2352.player.action.USB_PERMISSION"))
        assertNotNull(service.getPlayer())
        assertEquals(1, connects)
    }

    @Test @Config(sdk = [28, 31, 33, 35, 37]) fun permissionPendingIntentAndReceiverFlagsFollowSdk() {
        launch(false)
        val application = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val permission = application.registeredReceivers.single {
            it.intentFilter.hasAction("org.open2352.player.action.USB_PERMISSION")
        }
        val usb = application.registeredReceivers.single {
            it.intentFilter.hasAction(UsbManager.ACTION_USB_DEVICE_DETACHED) &&
                it.intentFilter.hasAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        val expectedReceiverFlags = if (android.os.Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0
        assertEquals(expectedReceiverFlags, permission.flags)
        assertEquals(expectedReceiverFlags, usb.flags)
        val pending = PendingIntent.getBroadcast(activity, 0,
            Intent("org.open2352.player.action.USB_PERMISSION").setPackage(activity.packageName),
            PendingIntent.FLAG_NO_CREATE or if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        assertNotNull(pending)
        val flags = Shadows.shadowOf(pending).flags
        assertTrue(flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
        assertEquals(android.os.Build.VERSION.SDK_INT >= 31, flags and PendingIntent.FLAG_MUTABLE != 0)
        bind()
        grant()
        permission(true)
        assertEquals(1, connects)
    }
}

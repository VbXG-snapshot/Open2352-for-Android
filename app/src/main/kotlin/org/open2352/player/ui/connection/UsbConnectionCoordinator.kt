package org.open2352.player.ui.connection

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import org.open2352.player.R
import org.open2352.player.usb.UsbCdDevice

/** Main-thread USB discovery/permission ownership; callbacks are presentation and rip effects only. */
class UsbConnectionCoordinator(
    private val context: Context,
    private val playback: PlaybackServiceBinding,
    private val applyPlayMode: () -> Unit,
    private val refreshPlayback: () -> Unit,
    private val connecting: (Boolean) -> Unit,
    private val cancelRip: () -> Unit,
    private val detached: () -> Unit,
    private val toast: (String) -> Unit
) {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager?
    private var currentDevice: UsbDevice? = null
    private var pendingDevice: UsbDevice? = null
    val hasDevice: Boolean get() = currentDevice != null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (ACTION_USB_PERMISSION != intent!!.action) return
            var device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            var granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device == null || (!granted && manager != null && manager.hasPermission(device))) {
                val devices = UsbCdDevice.find(manager)
                if (devices.isNotEmpty()) device = devices[0]
                granted = device != null && manager != null && manager.hasPermission(device)
            }
            // A mutable USB callback carries framework extras, not authority to substitute devices.
            if (device != null && device.deviceName != currentDevice?.deviceName) return
            if (granted && device != null && manager?.hasPermission(device) == true) {
                connectDevice(device)
            } else {
                toast(this@UsbConnectionCoordinator.context.getString(R.string.status_permission_denied))
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent!!.action
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED == action) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (device != null) requestOrConnect(device)
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED == action) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (device != null && currentDevice != null && device.deviceName == currentDevice!!.deviceName) {
                    handleDetached()
                }
            }
        }
    }

    fun registerReceivers() {
        val permission = IntentFilter(ACTION_USB_PERMISSION)
        val usb = IntentFilter()
        usb.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        usb.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(permissionReceiver, permission, Context.RECEIVER_NOT_EXPORTED)
            context.registerReceiver(stateReceiver, usb, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerLegacyPermissionReceiver(permission)
            context.registerReceiver(stateReceiver, usb)
        }
    }

    /** The old overload is only used before receiver export flags exist, and is signature-protected. */
    private fun registerLegacyPermissionReceiver(filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) return
        context.registerReceiver(permissionReceiver, filter,
            "org.open2352.player.permission.USB_PERMISSION", null)
    }

    /** Unregister in the original order; no additional pending-device or callback cleanup. */
    fun onDestroyed() {
        context.unregisterReceiver(permissionReceiver)
        context.unregisterReceiver(stateReceiver)
    }

    fun handleIntent(intent: Intent?) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) {
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (device != null) requestOrConnect(device)
        }
    }

    fun scanDevices() {
        if (manager == null) return
        if (currentDevice != null && manager.deviceList.containsKey(currentDevice!!.deviceName)) return
        val devices = UsbCdDevice.find(manager)
        if (devices.isEmpty()) return
        requestOrConnect(devices[0])
    }

    /** Listener installation precedes consuming the deferred device; refresh still follows this call. */
    fun onPlaybackBound() {
        if (pendingDevice != null) {
            val device = pendingDevice
            pendingDevice = null
            connectDevice(device)
        }
    }

    private fun requestOrConnect(device: UsbDevice?) {
        if (manager == null) return
        // Retaining player A means retaining its detach identity, not adopting candidate B.
        if (playback.hasPlayer() && currentDevice != null && currentDevice?.deviceName != device?.deviceName) return
        if (manager.hasPermission(device)) {
            connectDevice(device)
            return
        }
        currentDevice = device
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
        manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
    }

    private fun connectDevice(device: UsbDevice?) {
        currentDevice = device
        if (playback.bound) {
            if (playback.hasPlayer()) {
                connecting(false)
                applyPlayMode()
                refreshPlayback()
                return
            }
            connecting(true)
            playback.connectDevice(device)
            applyPlayMode()
        } else {
            pendingDevice = device
        }
    }

    private fun handleDetached() {
        currentDevice = null
        cancelRip()
        playback.deviceDetached()
        detached()
        toast(context.getString(R.string.status_device_detached))
        // Deliberately do not clear pendingDevice: the original late-bind behavior is characterized.
    }

    private companion object {
        const val ACTION_USB_PERMISSION = "org.open2352.player.action.USB_PERMISSION"
    }
}

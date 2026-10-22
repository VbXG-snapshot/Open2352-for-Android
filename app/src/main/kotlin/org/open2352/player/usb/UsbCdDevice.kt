package org.open2352.player.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
/** Discover supported BOT command interfaces; optical identity is established by INQUIRY. */
open class UsbCdDevice private constructor() {
    companion object {
        @JvmStatic fun find(mgr: UsbManager?): MutableList<UsbDevice> {
            val result = ArrayList<UsbDevice>()
            if (mgr == null) return result
            for (entry in mgr.deviceList.entries) {
                val dev = entry.value
                if (dev != null && hasMassStorageInterface(dev)) result.add(dev)
            }
            return result
        }

        internal fun supportsBot(intf: android.hardware.usb.UsbInterface): Boolean =
            intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceProtocol == 0x50 && intf.interfaceSubclass in listOf(0x02, 0x06)

        internal fun bulkEndpoints(intf: android.hardware.usb.UsbInterface): Pair<android.hardware.usb.UsbEndpoint, android.hardware.usb.UsbEndpoint>? {
            if (!supportsBot(intf)) return null
            var input: android.hardware.usb.UsbEndpoint? = null
            var output: android.hardware.usb.UsbEndpoint? = null
            for (index in 0 until intf.endpointCount) {
                val endpoint = intf.getEndpoint(index)
                if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (endpoint.direction == UsbConstants.USB_DIR_IN && input == null) input = endpoint
                if (endpoint.direction == UsbConstants.USB_DIR_OUT && output == null) output = endpoint
            }
            return if (input != null && output != null) Pair(input, output) else null
        }

        private fun hasMassStorageInterface(dev: UsbDevice): Boolean {
            for (i in 0 until dev.interfaceCount) {
                val intf: android.hardware.usb.UsbInterface? = dev.getInterface(i)
                if (intf != null && bulkEndpoints(intf) != null) return true
            }
            return false
        }
    }
}

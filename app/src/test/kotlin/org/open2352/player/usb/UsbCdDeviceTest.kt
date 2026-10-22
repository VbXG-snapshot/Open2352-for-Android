package org.open2352.player.usb

import android.hardware.usb.*
import android.content.Context
import android.os.Parcelable
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class) @Config(sdk = [28])
class UsbCdDeviceTest {
    private fun device(name: String, deviceClass: Int, interfaceClass: Int, protocol: Int): UsbDevice {
        val intf = ReflectionHelpers.callConstructor(UsbInterface::class.java, from(Int::class.javaPrimitiveType, 0), from(Int::class.javaPrimitiveType, 0), from(String::class.java, "interface"), from(Int::class.javaPrimitiveType, interfaceClass), from(Int::class.javaPrimitiveType, 99), from(Int::class.javaPrimitiveType, protocol))
        ReflectionHelpers.callInstanceMethod<Void>(intf, "setEndpoints", from(Array<Parcelable>::class.java, emptyArray<Parcelable>()))
        fun config(): UsbConfiguration {
            val config = ReflectionHelpers.callConstructor(UsbConfiguration::class.java, from(Int::class.javaPrimitiveType, 0), from(String::class.java, "config"), from(Int::class.javaPrimitiveType, 0), from(Int::class.javaPrimitiveType, 0))
            ReflectionHelpers.callInstanceMethod<Void>(config, "setInterfaces", from(Array<Parcelable>::class.java, arrayOf<Parcelable>(intf))); return config
        }
        for (c in UsbDevice::class.java.declaredConstructors) {
            if (c.parameterCount == 0) continue
            val types = c.parameterTypes; val args = arrayOfNulls<Any>(types.size); var ints = 0; var strings = 0
            for (i in types.indices) {
                if (types[i] == String::class.java) args[i] = if (strings++ == 0) name else "1.0"
                else if (types[i] == Int::class.javaPrimitiveType) args[i] = if (ints++ == 2) deviceClass else 0
                else if (types[i] == Array<UsbInterface>::class.java) args[i] = arrayOf(intf)
                else if (types[i] == Array<UsbConfiguration>::class.java) args[i] = arrayOf(config())
            }
            c.isAccessible = true; val device = c.newInstance(*args) as UsbDevice
            ReflectionHelpers.callInstanceMethod<Void>(device, "setConfigurations", from(Array<Parcelable>::class.java, arrayOf<Parcelable>(config()))); return device
        }
        throw AssertionError("No USB constructor")
    }
    @Test fun stage2DiscoveryRejectsUnsupportedProtocolAndSubclass() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.USB_SERVICE) as UsbManager
        val rejected = device("uas", 0, 8, 0x62)
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(rejected, false)
        assertFalse(UsbCdDevice.find(manager).contains(rejected))
    }

    @Test fun nullManagerReturnsFreshMutableEmptyList() {
        val first = UsbCdDevice.find(null); assertNotNull(first); assertTrue(first.isEmpty())
        // Result elements are non-null; verify list mutability with a valid device.
        first.add(device("mutable", 0, 3, 80)); assertEquals(1, first.size)
        assertTrue(UsbCdDevice.find(null).isEmpty())
    }
    @Test fun unsupportedClassEightDoesNotSelectDeviceAndPublicApiRemainsCompatible() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.USB_SERVICE) as UsbManager
        val accepted = device("accepted", 0, 8, 99); val rejected = device("rejected", 8, 3, 80)
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(accepted, false); Shadows.shadowOf(manager).addOrUpdateUsbDevice(rejected, false)
        val found = UsbCdDevice.find(manager); assertTrue(found.isEmpty())
        assertTrue(java.lang.reflect.Modifier.isStatic(UsbCdDevice::class.java.getMethod("find", UsbManager::class.java).modifiers)); assertFalse(java.lang.reflect.Modifier.isFinal(UsbCdDevice::class.java.modifiers))
    }
}

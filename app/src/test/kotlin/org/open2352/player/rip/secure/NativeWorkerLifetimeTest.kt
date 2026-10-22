package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class NativeWorkerLifetimeTest {
    @Test fun cancellationKeepsHandleAliveUntilActualWorkerReturns() {
        val type = try { Class.forName("org.open2352.player.rip.secure.NativeWorkerLifetime") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("Native worker lifetime missing", type)
        val events = mutableListOf<String>()
        val cancelled: (Long) -> Unit = { events.add("cancel:$it") }
        val released: (Long) -> Unit = { events.add("release:$it") }
        val lifetime = type!!.constructors.single().newInstance(cancelled, released)
        type.getMethod("install", Long::class.javaPrimitiveType).invoke(lifetime, 41L)
        type.getMethod("cancel").invoke(lifetime)
        type.getMethod("cancel").invoke(lifetime)
        assertEquals(listOf("cancel:41"), events)
        type.getMethod("workerFinished").invoke(lifetime)
        type.getMethod("cancel").invoke(lifetime)
        assertEquals(listOf("cancel:41", "release:41"), events)
    }

    @Test fun cancellationBeforeInstallationIsDeliveredWithoutReleasingWorkerHandle() {
        val type = try { Class.forName("org.open2352.player.rip.secure.NativeWorkerLifetime") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("Native worker lifetime missing", type)
        val events = mutableListOf<String>()
        val cancelled: (Long) -> Unit = { events.add("cancel:$it") }
        val released: (Long) -> Unit = { events.add("release:$it") }
        val lifetime = type!!.constructors.single().newInstance(cancelled, released)
        type.getMethod("cancel").invoke(lifetime)
        type.getMethod("install", Long::class.javaPrimitiveType).invoke(lifetime, 42L)
        assertEquals(listOf("cancel:42"), events)
        type.getMethod("workerFinished").invoke(lifetime)
        assertEquals(listOf("cancel:42", "release:42"), events)
    }
}

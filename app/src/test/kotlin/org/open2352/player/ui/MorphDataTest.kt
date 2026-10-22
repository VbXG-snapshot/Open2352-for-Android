package org.open2352.player.ui

import org.junit.Test
import org.junit.Assert.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.lang.reflect.Modifier

class MorphDataTest {
    private fun bits(values: FloatArray, length: Int, expected: String) {
        assertEquals(length, values.size)
        val bytes = ByteBuffer.allocate(length * 4)
        for (value in values) bytes.putInt(value.toRawBits())
        val hex = StringBuilder()
        for (b in MessageDigest.getInstance("SHA-256").digest(bytes.array())) hex.append("%02x".format(b.toInt() and 255))
        assertEquals(expected, hex.toString())
    }
    @Test fun everyFloatRawBitAndFrameDimensionMatchesBaseline() {
        assertEquals(15, MorphData.FRAMES)
        bits(MorphData.OP0, 16, "3daac1c8aa5b0e4adf94b55b10a43e7009108214b598508faac790926dc9b2b7")
        bits(MorphData.V0, 128, "33ac83b4a8e0c5f30133ea7b7bfc069ded9e9c91253d1465be8e385a3dbe3199")
        bits(MorphData.OP1, 16, "3daac1c8aa5b0e4adf94b55b10a43e7009108214b598508faac790926dc9b2b7")
        bits(MorphData.V1, 128, "fb36372048c3c10d0cb65644fa7aad28d1f2805971097b6bdee0981102aed0cf")
        bits(MorphData.OP2, 16, "34c0c927ba471599b70a9ac09aab42578603cca3aba2065c3eff7a6a5b733656")
        bits(MorphData.V2, 128, "53ecbcc864d922a37b7929e741be73d29a486e288b430490741c5c549f1dca1e")
    }
    @Test fun staticArraysKeepIdentityAndMutableContents() {
        for (name in arrayOf("OP0", "V0", "OP1", "V1", "OP2", "V2")) {
            val field = MorphData::class.java.getDeclaredField(name).also { it.isAccessible = true }
            assertTrue(Modifier.isStatic(field.modifiers)); assertTrue(Modifier.isFinal(field.modifiers))
            val values = field.get(null) as FloatArray
            val saved = values[0]
            try { values[0] = -12.5f; assertSame(values, field.get(null)); assertEquals(-12.5f, (field.get(null) as FloatArray)[0], 0f) }
            finally { values[0] = saved }
        }
    }
}

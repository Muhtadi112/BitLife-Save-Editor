package com.adi.bitlifesaveeditor

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NrbfBalancePatchEngineTest {
    private fun source() = NrbfBalanceLocatorTest().fixture(bankBalanceValue = 12345.5)

    @Test
    fun patchesOnlyLocatedDoubleAndPreservesOriginal() {
        val original = source()
        val originalHash = NrbfBalancePatchEngine.sha256(original)
        val inspection = NrbfBalancePatchEngine.inspect(original)
        assertNotNull(inspection)

        val edited = NrbfBalancePatchEngine.patch(original, inspection!!, 9_876_543.25)
        assertNotNull(edited)
        assertEquals(originalHash, NrbfBalancePatchEngine.sha256(original))
        assertEquals(12345.5, NrbfBalanceLocator.locate(original)!!.value, 0.0)
        assertEquals(9_876_543.25, NrbfBalanceLocator.locate(edited!!)!!.value, 0.0)
        assertTrue(NrbfBalancePatchEngine.verify(original, edited, inspection, 9_876_543.25))

        val changed = original.indices.filter { original[it] != edited[it] }
        assertTrue(changed.isNotEmpty())
        assertTrue(changed.all {
            it in inspection.location.offset until inspection.location.offset + java.lang.Double.BYTES
        })
    }

    @Test
    fun rejectsInspectionReusedWithDifferentSource() {
        val original = source()
        val inspection = NrbfBalancePatchEngine.inspect(original)!!
        val changed = original.copyOf().also {
            it[inspection.location.offset] = (it[inspection.location.offset].toInt() xor 1).toByte()
        }
        assertNull(NrbfBalancePatchEngine.patch(changed, inspection, 500.0))
    }

    @Test
    fun rejectsInvalidAmountsAndMalformedOutput() {
        val original = source()
        val inspection = NrbfBalancePatchEngine.inspect(original)!!
        assertNull(NrbfBalancePatchEngine.patch(original, inspection, Double.NaN))
        assertNull(NrbfBalancePatchEngine.patch(original, inspection, Double.POSITIVE_INFINITY))
        assertNull(NrbfBalancePatchEngine.patch(original, inspection, -1.0))
        assertNull(NrbfBalancePatchEngine.patch(original, inspection, NrbfBalancePatchEngine.MAX_BALANCE * 2))

        val tampered = original.copyOf()
        tampered[inspection.location.offset + 8] = 1
        assertFalse(NrbfBalancePatchEngine.verify(original, tampered, inspection, 12345.5))
    }
}

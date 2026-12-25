package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeDiffTest {

    @Test
    fun returnsNullWithoutPreviousSnapshot() {
        assertNull(UiTreeDiff.diff(null, "[e1] Button \"OK\" @100,200"))
        assertNull(UiTreeDiff.diff("", "[e1] Button \"OK\" @100,200"))
    }

    @Test
    fun ignoresVolatileElementIdsWhenUnchanged() {
        val prev = """
            [e1] TextView "Wi-Fi" @100,200
            [e2] Switch "On" @900,200 checked
        """.trimIndent()
        val curr = """
            [e5] TextView "Wi-Fi" @100,200
            [e6] Switch "On" @900,200 checked
        """.trimIndent()
        assertEquals("(no UI changes)", UiTreeDiff.diff(prev, curr))
    }

    @Test
    fun reportsAddedAndRemovedLines() {
        val prev = """
            [e1] TextView "Settings" @100,100
            [e2] Button "Connect" @500,500
        """.trimIndent()
        val curr = """
            [e1] TextView "Settings" @100,100
            [e2] Button "Disconnect" @500,500
            [e3] TextView "Connected" @500,600
        """.trimIndent()
        val diff = UiTreeDiff.diff(prev, curr)!!
        assertTrue(diff.contains("UI diff (+2 / -1)"))
        assertTrue(diff.contains("- [e2] Button \"Connect\" @500,500"))
        assertTrue(diff.contains("+ [e2] Button \"Disconnect\" @500,500"))
        assertTrue(diff.contains("+ [e3] TextView \"Connected\" @500,600"))
    }
}

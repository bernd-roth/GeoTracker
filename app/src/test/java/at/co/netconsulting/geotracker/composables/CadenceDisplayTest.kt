package at.co.netconsulting.geotracker.composables

import org.junit.Assert.assertEquals
import org.junit.Test

class CadenceDisplayTest {
    @Test
    fun `running average preserves half cycles as whole steps`() {
        val display = cadenceDisplayFor("Running")

        assertEquals(163, display.average(listOf(81, 82)))
    }

    @Test
    fun `running average rounds to the nearest step after conversion`() {
        val display = cadenceDisplayFor("Running")

        assertEquals(163, display.average(listOf(81, 81, 82)))
        assertEquals(164, display.average(listOf(81, 82, 82, 82)))
    }

    @Test
    fun `cycling average rounds to the nearest cycle`() {
        val display = cadenceDisplayFor("Cycling")

        assertEquals(82, display.average(listOf(81, 82)))
    }
}

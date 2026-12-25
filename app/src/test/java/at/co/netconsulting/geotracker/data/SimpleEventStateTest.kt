package at.co.netconsulting.geotracker.data

import kotlin.test.Test
import kotlin.test.assertEquals

class SimpleEventStateTest {
    @Test
    fun `reselecting the current family keeps the recorded details`() {
        val event = SimpleEventState(
            sportFamily = "Running",
            discipline = "Trail Running",
            eventFormat = "Backyard Ultra"
        )

        assertEquals(event, event.withSportFamily("Running"))
    }

    @Test
    fun `changing family clears the previous discipline and running mode`() {
        val event = SimpleEventState(
            sportFamily = "Running",
            discipline = "Road Running",
            eventFormat = "Wings for Life Run"
        )

        val updated = event.withSportFamily("Cycling")

        assertEquals("Cycling", updated.sportFamily)
        assertEquals("", updated.discipline)
        assertEquals("", updated.eventFormat)
    }

    @Test
    fun `changing family preserves a custom event format`() {
        val event = SimpleEventState(sportFamily = "Imported sport", eventFormat = "24 h")

        assertEquals("24 h", event.withSportFamily("Hiking").eventFormat)
    }
}

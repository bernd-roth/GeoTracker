package at.co.netconsulting.geotracker.composables

import at.co.netconsulting.geotracker.data.EventWithTotalDistance
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class ActivitySummaryTest {
    @Test
    fun `January 1 run creates a new year even during the previous ISO year`() {
        val years = activitySummaryByYear(listOf(
            run(1, "2026-12-31", 8000.0),
            run(2, "2027-01-01", 5250.0)
        ))

        assertEquals(listOf(2027, 2026), years.keys.toList())
        val december = years.getValue(2026)
        val january = years.getValue(2027)
        assertEquals(8.0, december.totalKm)
        assertEquals(5.25, january.totalKm)
        assertEquals(13.25, years.values.sumOf { it.totalKm })

        val firstWeek = january.weeks.single()
        assertEquals(2026 to 53, firstWeek.isoWeek)
        assertEquals(LocalDate.of(2027, 1, 1), firstWeek.start)
        assertEquals(LocalDate.of(2027, 1, 3), firstWeek.end)
        assertEquals(5.25, firstWeek.totalKm)
        assertEquals(mapOf("Running" to 5.25), firstWeek.sportKm)
        assertEquals(listOf(2), january.activities(firstWeek, "Running").map { it.eventId })

        val lastWeek = december.weeks.single()
        assertEquals(LocalDate.of(2026, 12, 28), lastWeek.start)
        assertEquals(LocalDate.of(2026, 12, 31), lastWeek.end)
        assertEquals(listOf(1), december.activities(lastWeek, "Running").map { it.eventId })
    }

    @Test
    fun `the first Monday of 2027 appears above the January portion of week 53`() {
        val summary = activitySummaryByYear(listOf(
            run(1, "2027-01-01", 1000.0),
            run(2, "2027-01-03", 2000.0),
            run(3, "2027-01-04", 4000.0)
        )).getValue(2027)

        assertEquals(listOf(2027 to 1, 2026 to 53), summary.weeks.map { it.isoWeek })
        assertEquals(listOf(4.0, 3.0), summary.weeks.map { it.totalKm })
        assertEquals(7.0, summary.totalKm)
    }

    @Test
    fun `December in ISO week 1 stays separate from both January weeks`() {
        fun triathlon(id: Int, date: String, swimMeters: Double) = EventWithTotalDistance(
            id, "Race", "Triathlon", date, 10000.0, mapOf("Swim" to swimMeters)
        )
        val years = activitySummaryByYear(listOf(
            triathlon(1, "2025-01-01", 500.0),
            triathlon(2, "2025-12-29", 750.0),
            triathlon(3, "2026-01-01", 1000.0)
        ))

        val summary = years.getValue(2025)
        assertEquals(20.0, summary.totalKm)
        assertEquals(listOf(2026 to 1, 2025 to 1), summary.weeks.map { it.isoWeek })
        val december = summary.weeks.first()
        assertEquals(LocalDate.of(2025, 12, 31), december.end)
        assertEquals(mapOf("Swim" to 0.75), december.disciplineKm["Triathlon"])
        assertEquals(listOf(2), summary.activities(december, "Triathlon", "Swim").map { it.eventId })
    }

    private fun run(id: Int, date: String, meters: Double) =
        EventWithTotalDistance(id, "Run", "Running", date, meters)
}

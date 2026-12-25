package at.co.netconsulting.geotracker.data

import at.co.netconsulting.geotracker.domain.Event

data class SimpleEventState(
    val eventId: Int = 0,
    val eventName: String = "",
    val eventDate: String = "",
    val artOfSport: String = "",
    val sportFamily: String = "",
    val discipline: String = "",
    val eventFormat: String = "",
    val comment: String = "",
    val clothing: String = "",
    val stageGroupName: String = "",
    val stageOrder: String = "",

    // Original event to detect changes
    val originalEvent: Event? = null
) {
    fun withSportFamily(family: String): SimpleEventState {
        if (family.equals(sportFamily, ignoreCase = true)) return copy(sportFamily = family)

        // A discipline or special running mode takes precedence over the family in legacySportType().
        val runningMode = SportCatalog.runningRecordingModes.any { it.equals(eventFormat.trim(), ignoreCase = true) }
        return copy(
            sportFamily = family,
            discipline = "",
            eventFormat = if (family != SportCatalog.RUNNING && runningMode) "" else eventFormat
        )
    }
}

package at.co.netconsulting.geotracker.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.co.netconsulting.geotracker.domain.Metric
import org.osmdroid.util.GeoPoint

data class RouteRerunData(
    val points: List<GeoPoint>,
    val isRerun: Boolean = true,
    val eventId: Int? = null,
    val totalDistance: Double? = null
)

class RouteRerunPlayback(val route: RouteRerunData) {
    var progress by mutableFloatStateOf(0f)
    var showSpeedLegend by mutableStateOf(true)
}

data class RouteDisplayData(
    val points: List<GeoPoint>,
    val eventId: Int? = null,
    val showSlopeColors: Boolean = false,
    val metrics: List<Metric>? = null
)

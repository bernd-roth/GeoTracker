package at.co.netconsulting.geotracker.tools

import at.co.netconsulting.geotracker.data.RouteWeatherData
import at.co.netconsulting.geotracker.data.WeatherForecast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EventWeatherPersistenceTest {
    @Test
    fun recordedForecastSurvivesReplacingTheCurrentMapWeather() {
        val context = RuntimeEnvironment.getApplication()
        val point = GeoPoint(48.2, 16.4)
        val sample = WeatherForecast(
            point.latitude, point.longitude, 6.0, 0.0, 0.0, 50, 0.0, 0.0, 0,
            "2026-11-24T16:00:00Z", isDay = false
        )
        val firstForecast = RouteWeatherData(listOf(point), listOf(sample), 1L, sample.forecastTime)
        val secondForecast = firstForecast.copy(weatherForecasts = listOf(sample.copy(temperature = 10.0)))

        GpxPersistenceUtil.saveEventWeather(context, 1, firstForecast)
        GpxPersistenceUtil.saveWeatherOverlay(context, secondForecast)
        GpxPersistenceUtil.saveEventWeather(context, 2, secondForecast)
        GpxPersistenceUtil.clearWeatherOverlay(context)

        assertNull(GpxPersistenceUtil.loadWeatherOverlay(context))
        assertEquals(firstForecast, GpxPersistenceUtil.loadEventWeather(context, 1))
        assertEquals(secondForecast, GpxPersistenceUtil.loadEventWeather(context, 2))

        GpxPersistenceUtil.deleteEventWeather(context, 1)
        assertNull(GpxPersistenceUtil.loadEventWeather(context, 1))
        assertEquals(secondForecast, GpxPersistenceUtil.loadEventWeather(context, 2))
    }
}

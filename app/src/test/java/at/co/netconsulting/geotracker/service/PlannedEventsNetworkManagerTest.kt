package at.co.netconsulting.geotracker.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import at.co.netconsulting.geotracker.domain.FitnessTrackerDatabase
import at.co.netconsulting.geotracker.domain.PlannedEvent
import at.co.netconsulting.geotracker.domain.PlannedEventSync
import at.co.netconsulting.geotracker.domain.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlannedEventsNetworkManagerTest {
    @Test
    fun editsUseTheConfirmedServerIdEvenAfterReorderingAndPartialFailure() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        context.getSharedPreferences("UserSettings", Context.MODE_PRIVATE).edit()
            .putString("websocketserver", "example.org").putString("firstname", "Alice")
            .putInt("current_user_id", 1).commit()
        val database = FitnessTrackerDatabase.getInstance(context)
        database.userDao().insertUser(User(1, "Alice", "", "", 60f, 170f))
        val dao = database.plannedEventDao()
        val race = PlannedEvent(
            plannedEventId = 7, userId = 1, plannedEventName = "Race", plannedEventDate = "2027-01-02",
            plannedEventType = "Running", plannedEventCountry = "Austria", plannedEventCity = "Vienna",
            plannedLatitude = null, plannedLongitude = null
        )
        dao.insertPlannedEvent(race)
        dao.insertPlannedEvent(race.copy(plannedEventId = 8, plannedEventName = "Other", plannedEventDate = "2027-01-03"))
        dao.saveSyncRecords(listOf(PlannedEventSync(8, null, null, "Old", "2026-12-01", "Italy", "Rome")))

        val requests = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("PUT", request.method)
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            requests.add(JSONObject(buffer.readUtf8()))
            val data = if (requests.size == 1) {
                """{"planned_event_ids":[null,91],"uploaded_count":1,"error_count":1,"errors":["Conflict"]}"""
            } else {
                """{"planned_event_ids":[91,92],"uploaded_count":2,"error_count":0}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"data":$data}""".toResponseBody()).build()
        }.build()
        val first = PlannedEventsNetworkManager(context, client).uploadPlannedEvents()
        assertFalse(first.success)
        assertEquals("Conflict", first.message)
        val initial = requests.single().getJSONArray("events")
        assertEquals("Old", initial.getJSONObject(0).getJSONObject("originalEvent").getString("plannedEventName"))
        assertFalse(initial.getJSONObject(1).has("remotePlannedEventId"))

        // The editor can still hold a pre-upload copy. Moving the race changes upload order.
        dao.updatePlannedEvent(race.copy(plannedEventName = "Trail", plannedEventDate = "2027-02-01"))
        val second = PlannedEventsNetworkManager(context, client).uploadPlannedEvents()
        assertTrue(second.message, second.success)
        val edited = requests.last().getJSONArray("events")
        assertEquals("Trail", edited.getJSONObject(0).getString("plannedEventName"))
        assertEquals(91, edited.getJSONObject(0).getInt("remotePlannedEventId"))
        assertEquals("Old", edited.getJSONObject(1).getJSONObject("originalEvent").getString("plannedEventName"))
        val server = "https://example.org/api"
        assertEquals(mapOf(7 to 91, 8 to 92), dao.getSyncRecords(1, server).associate { it.plannedEventId to it.remoteId })
        assertTrue(dao.getSyncRecords(1, "https://another.example.org/api").isEmpty())
        dao.deletePlannedEvent(race)
        assertEquals(92, dao.getSyncRecords(1, server).single().remoteId)
    }
}

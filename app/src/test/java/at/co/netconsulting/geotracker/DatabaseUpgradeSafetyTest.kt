package at.co.netconsulting.geotracker

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import at.co.netconsulting.geotracker.domain.FitnessTrackerDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseUpgradeSafetyTest {
    private fun createSavedDatabase(name: String, version: Int) {
        val context = RuntimeEnvironment.getApplication()
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name).callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    javaClass.getResourceAsStream("/database-v29.sql")!!.bufferedReader().use { it.readText() }
                        .split(';').filter { it.isNotBlank() }.forEach { db.execSQL(it) }
                    db.execSQL("INSERT INTO User (userId, firstName, lastName, birthDate, weight, height, bmi) VALUES (1, 'Saved', 'Owner', '2000-01-01', 70, 180, 21.6)")
                    db.execSQL("""
                        INSERT INTO planned_events (
                            plannedEventId, userId, plannedEventName, plannedEventDate, plannedEventEndDate,
                            plannedEventType, plannedEventCountry, plannedEventCity, isEnteredAndFinished,
                            website, comment, reminderDateTime, isReminderActive, isRecurring, recurringType,
                            recurringInterval, recurringEndDate, recurringDaysOfWeek
                        ) VALUES (1, 1, 'Saved race', '2026-12-30', '2027-01-02', '', 'Austria', 'Vienna',
                            0, '', '', '', 0, 0, '', 1, '', '')
                    """.trimIndent())
                    db.execSQL("INSERT INTO events (eventId, userId, eventName, eventDate, artOfSport, comment, isUploaded) VALUES (7, 1, 'Saved event', '2026-10-01', 'Running', 'keep', 0)")
                    db.execSQL("INSERT INTO locations (eventId, latitude, longitude, altitude, backyardLap) VALUES (7, 48.0, 16.0, 100, 0)")
                    db.execSQL("INSERT INTO metrics (eventId, heartRate, heartRateDevice, speed, distance, lap, timeInMilliseconds, unity, elevation, elevationGain, elevationLoss, slope) VALUES (7, 120, 'sensor', 3, 1000, 1, 123456, 'km/h', 100, 5, 0, 0)")
                    db.execSQL("INSERT INTO weather (eventId, weatherRestApi, temperature, windSpeed, windDirection, relativeHumidity) VALUES (7, 'saved', 20, 2, 'N', 50)")
                    db.execSQL("INSERT INTO event_media (eventId, mediaUuid, mediaType, fileExtension, sortOrder, isUploaded, fileSizeBytes, createdAt) VALUES (7, 'saved-photo', 'image', 'jpg', 0, 0, 1234, 1000)")
                    db.execSQL("INSERT INTO lap_times (sessionId, eventId, lapNumber, startTime, endTime, distance) VALUES ('saved-session', 7, 1, 1000, 301000, 1000)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
    }

    @Test fun `production builder migrates complete version 29 database preserving recordings and children`() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        val name = "saved-v29.db"
        createSavedDatabase(name, 29)
        val database = FitnessTrackerDatabase.buildDatabase(context, name)
        try {
            assertEquals("Saved event", database.eventDao().getEventById(7)!!.eventName)
            assertEquals(1, database.userDao().getUserCount())
            assertEquals(1, database.locationDao().getLocationsForEvent(7).size)
            assertEquals(1000.0, database.metricDao().getMetricsByEventId(7).single().distance, 0.0)
            assertEquals(1, database.weatherDao().getWeatherForEvent(7).size)
            assertEquals(1, database.lapTimeDao().getLapTimesByEvent(7).size)
            assertNull(database.eventDao().getEventById(7)!!.stageGroupId)
            database.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            val media = database.eventMediaDao().getMediaForEvent(7).single()
            assertEquals("saved-photo", media.mediaUuid)
            assertNull(media.latitude)
            assertNull(media.longitude)
            assertNull(media.videoRecordedAtMillis)
            assertFalse(media.locationEstimated)
            database.eventMediaDao().updateLocation(media.mediaId, 48.2, 16.3)
            // Older servers omit coordinates; uploading must retain locally extracted GPS.
            database.eventMediaDao().updateMediaUploadStatus(media.mediaId, true, "/thumb", "/full")
            assertEquals(48.2, database.eventMediaDao().getMediaById(media.mediaId)!!.latitude!!, 0.0)
            database.eventMediaDao().updateMediaUploadStatus(media.mediaId, true, "/thumb", "/full",
                40.0, 10.0, locationEstimated = true)
            val retained = database.eventMediaDao().getMediaById(media.mediaId)!!
            assertEquals(48.2, retained.latitude!!, 0.0)
            assertFalse(retained.locationEstimated)
            assertEquals(34, database.openHelper.writableDatabase.version)
            val plannedEvents = database.plannedEventDao()
            val savedRace = plannedEvents.getPlannedEventById(1)!!
            assertEquals(1, savedRace.annualRepeatYears)
            assertEquals(savedRace, plannedEvents.getPlannedEventsForYear(1, "2027-01-01", "2027-12-31").first().single())
            assertTrue(plannedEvents.getPlannedEventsForYear(1, "2028-01-01", "2028-12-31").first().isEmpty())
            val series = savedRace.copy(annualRepeatYears = 3)
            plannedEvents.updatePlannedEvent(series)
            assertEquals(series, plannedEvents.getPlannedEventsForYear(1, "2028-01-01", "2028-12-31").first().single())
            plannedEvents.updatePlannedEvent(series.copy(plannedEventName = "Renamed", plannedEventCity = "Graz"))
            val original = plannedEvents.getSyncRecords(1, "https://example.org/api").single()
            assertNull(original.remoteId)
            assertEquals("Saved race", original.name)
            assertEquals("2026-12-30", original.date)
            assertEquals("Austria", original.country)
            assertEquals("Vienna", original.city)
        } finally { database.close(); context.deleteDatabase(name) }
    }

    @Test fun `missing upgrade and downgrade paths fail without deleting saved rows`() {
        val context = RuntimeEnvironment.getApplication()
        for (version in listOf(2, 35)) {
            val name = "unsupported-$version.db"
            createSavedDatabase(name, version)
            val database = FitnessTrackerDatabase.buildDatabase(context, name)
            try {
                try { database.openHelper.writableDatabase; fail("Unsupported version should fail without recreating tables") }
                catch (expected: IllegalStateException) { assertTrue(expected.message.orEmpty().contains("migration", ignoreCase = true)) }
            } finally { database.close() }
            val saved = SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                assertEquals(version, saved.version)
                saved.rawQuery("SELECT eventName FROM events WHERE eventId = 7", null).use { assertTrue(it.moveToFirst()); assertEquals("Saved event", it.getString(0)) }
                saved.rawQuery("SELECT COUNT(*) FROM metrics", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
            } finally { saved.close(); context.deleteDatabase(name) }
        }
    }
}

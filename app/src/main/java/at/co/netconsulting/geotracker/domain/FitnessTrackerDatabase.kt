package at.co.netconsulting.geotracker.domain

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import at.co.netconsulting.geotracker.repository.*
import android.util.Log

@Database(
    entities = [
        StageGroup::class,
        User::class,
        Event::class,
        Metric::class,
        Location::class,
        Weather::class,
        DeviceStatus::class,
        CurrentRecording::class,
        LapTime::class,
        PlannedEvent::class,
        PlannedEventSync::class,
        Clothing::class,
        WheelSprocket::class,
        Network::class,
        Waypoint::class,
        EventMedia::class,
        DisciplineTransition::class,
        WaypointPhoto::class
    ],
    version = 34,
    exportSchema = false
)
abstract class FitnessTrackerDatabase : RoomDatabase() {
    abstract fun stageGroupDao(): StageGroupDao
    abstract fun userDao(): UserDao
    abstract fun eventDao(): EventDao
    abstract fun metricDao(): MetricDao
    abstract fun locationDao(): LocationDao
    abstract fun weatherDao(): WeatherDao
    abstract fun deviceStatusDao(): DeviceStatusDao
    abstract fun currentRecordingDao(): CurrentRecordingDao
    abstract fun lapTimeDao(): LapTimeDao

    // DAOs for additional entities
    abstract fun plannedEventDao(): PlannedEventDao
    abstract fun clothingDao(): ClothingDao
    abstract fun wheelSprocketDao(): WheelSprocketDao
    abstract fun networkDao(): NetworkDao
    abstract fun waypointDao(): WaypointDao
    abstract fun eventMediaDao(): EventMediaDao
    abstract fun disciplineTransitionDao(): DisciplineTransitionDao
    abstract fun waypointPhotoDao(): WaypointPhotoDao

    companion object {
        @Volatile
        private var INSTANCE: FitnessTrackerDatabase? = null
        private const val TAG = "FitnessTrackerDB"

        // ✅ ALL EXISTING MIGRATIONS (keeping all your existing ones)
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("""
                    CREATE TABLE metrics_new (
                        metricId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventId INTEGER NOT NULL,
                        heartRate INTEGER NOT NULL,
                        heartRateDevice TEXT NOT NULL,
                        speed REAL NOT NULL,
                        distance REAL NOT NULL,
                        cadence INTEGER,
                        lap INTEGER NOT NULL,
                        timeInMilliseconds INTEGER NOT NULL,
                        unity TEXT NOT NULL,
                        elevation REAL NOT NULL,
                        elevationGain REAL NOT NULL,
                        elevationLoss REAL NOT NULL,
                        FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                    )
                """)

                database.execSQL("""
                    INSERT INTO metrics_new (
                        metricId, eventId, heartRate, heartRateDevice, 
                        speed, distance, cadence, lap, 
                        timeInMilliseconds, unity, 
                        elevation, elevationGain, elevationLoss
                    )
                    SELECT 
                        metricId, eventId, heartRate, heartRateDevice, 
                        speed, distance, cadence, lap, 
                        timeInMilliseconds, unity, 
                        0, 0, 0
                    FROM metrics
                """)

                database.execSQL("DROP TABLE metrics")
                database.execSQL("ALTER TABLE metrics_new RENAME TO metrics")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("DROP INDEX IF EXISTS index_device_status_eventId")

                database.execSQL("""
                    CREATE TABLE device_status_new (
                        deviceStatusId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventId INTEGER NOT NULL,
                        numberOfSatellites TEXT NOT NULL,
                        sensorAccuracy TEXT NOT NULL,
                        signalStrength TEXT NOT NULL,
                        batteryLevel TEXT NOT NULL,
                        connectionStatus TEXT NOT NULL,
                        sessionId TEXT NOT NULL,
                        FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                    )
                """)

                try {
                    database.execSQL("""
                        INSERT INTO device_status_new (
                            deviceStatusId, eventId, numberOfSatellites, sensorAccuracy,
                            signalStrength, batteryLevel, connectionStatus, sessionId
                        )
                        SELECT 
                            deviceStatusId, eventId, numberOfSatellites, sensorAccuracy,
                            signalStrength, batteryLevel, connectionStatus, sessionId
                        FROM device_status
                    """)
                } catch (e: Exception) {
                    // Continue with migration anyway
                }

                database.execSQL("DROP TABLE IF EXISTS device_status")
                database.execSQL("ALTER TABLE device_status_new RENAME TO device_status")
                database.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_device_status_eventId ON device_status(eventId)
                """)
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS current_recording (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId TEXT NOT NULL,
                        eventId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        latitude REAL NOT NULL,
                        longitude REAL NOT NULL,
                        altitude REAL NOT NULL,
                        speed REAL NOT NULL,
                        distance REAL NOT NULL,
                        lap INTEGER NOT NULL,
                        currentLapDistance REAL NOT NULL,
                        movementDuration TEXT NOT NULL,
                        inactivityDuration TEXT NOT NULL,
                        movementStateJson TEXT NOT NULL,
                        lazyStateJson TEXT NOT NULL,
                        startDateTimeEpoch INTEGER NOT NULL
                    )
                """)

                database.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_current_recording_sessionId 
                    ON current_recording(sessionId)
                """)

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS lap_times (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId TEXT NOT NULL,
                        eventId INTEGER NOT NULL,
                        lapNumber INTEGER NOT NULL,
                        startTime INTEGER NOT NULL,
                        endTime INTEGER NOT NULL,
                        distance REAL NOT NULL
                    )
                """)

                database.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_lap_times_sessionId 
                    ON lap_times(sessionId)
                """)

                database.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_lap_times_eventId 
                    ON lap_times(eventId)
                """)
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("DROP TABLE IF EXISTS current_recording")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS current_recording (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId TEXT NOT NULL,
                        eventId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        latitude REAL NOT NULL,
                        longitude REAL NOT NULL,
                        altitude REAL NOT NULL,
                        speed REAL NOT NULL,
                        distance REAL NOT NULL,
                        lap INTEGER NOT NULL,
                        currentLapDistance REAL NOT NULL,
                        movementDuration TEXT NOT NULL,
                        inactivityDuration TEXT NOT NULL,
                        movementStateJson TEXT NOT NULL,
                        lazyStateJson TEXT NOT NULL,
                        startDateTimeEpoch INTEGER NOT NULL
                    )
                """)

                database.execSQL("CREATE INDEX IF NOT EXISTS index_current_recording_sessionId ON current_recording(sessionId)")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Completely drop and recreate the problematic table
                database.execSQL("DROP TABLE IF EXISTS current_recording")
                database.execSQL("DROP INDEX IF EXISTS index_current_recording_sessionId")

                // Create the table with exactly the schema Room expects
                database.execSQL("""
                    CREATE TABLE current_recording (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId TEXT NOT NULL,
                        eventId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        latitude REAL NOT NULL,
                        longitude REAL NOT NULL,
                        altitude REAL NOT NULL,
                        speed REAL NOT NULL,
                        distance REAL NOT NULL,
                        lap INTEGER NOT NULL,
                        currentLapDistance REAL NOT NULL,
                        movementDuration TEXT NOT NULL,
                        inactivityDuration TEXT NOT NULL,
                        movementStateJson TEXT NOT NULL,
                        lazyStateJson TEXT NOT NULL,
                        startDateTimeEpoch INTEGER NOT NULL
                    )
                """)

                // Create the index exactly as Room expects
                database.execSQL("CREATE INDEX index_current_recording_sessionId ON current_recording(sessionId)")
            }
        }

        // MIGRATION 7->8: Add practical fields (no power/advanced running dynamics)
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Add practical columns to metrics table that can be collected without expensive hardware
                database.execSQL("ALTER TABLE metrics ADD COLUMN steps INTEGER")
                database.execSQL("ALTER TABLE metrics ADD COLUMN strideLength REAL")
                database.execSQL("ALTER TABLE metrics ADD COLUMN temperature REAL")
                database.execSQL("ALTER TABLE metrics ADD COLUMN accuracy REAL")

                // Create missing tables that exist in your entities but not in database

                // Planned Events table
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS planned_events (
                        plannedEventId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        userId INTEGER NOT NULL,
                        plannedEventName TEXT NOT NULL,
                        plannedEventDate TEXT NOT NULL,
                        plannedEventType TEXT NOT NULL,
                        plannedEventCountry TEXT NOT NULL,
                        plannedEventCity TEXT NOT NULL,
                        plannedLatitude REAL,
                        plannedLongitude REAL,
                        FOREIGN KEY (userId) REFERENCES User(userId) ON DELETE CASCADE
                    )
                """)

                // Clothing table
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS clothing (
                        clothingId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventId INTEGER NOT NULL,
                        clothing TEXT NOT NULL,
                        FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                    )
                """)

                // Wheel Sprocket table
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS wheel_sprocket (
                        wheelId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventId INTEGER NOT NULL,
                        wheelSize REAL,
                        sprocket INTEGER,
                        FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                    )
                """)

                // Network table
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS network (
                        networkId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        eventId INTEGER NOT NULL,
                        websocketIpAddress TEXT NOT NULL,
                        restApiAddress TEXT NOT NULL,
                        FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                    )
                """)

                // Create indices for foreign keys
                database.execSQL("CREATE INDEX IF NOT EXISTS index_planned_events_userId ON planned_events(userId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_clothing_eventId ON clothing(eventId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_wheel_sprocket_eventId ON wheel_sprocket(eventId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_network_eventId ON network(eventId)")
            }
        }

        // NEW MIGRATION 8->9: Add competitions fields to planned_events table
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE planned_events ADD COLUMN isEnteredAndFinished INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN website TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN comment TEXT NOT NULL DEFAULT ''")
            }
        }

        // NEW MIGRATION 9->10: Add reminder fields to planned_events table
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE planned_events ADD COLUMN reminderDateTime TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN isReminderActive INTEGER NOT NULL DEFAULT 0")
            }
        }

        // NEW MIGRATION 10->11: Add recurring reminder fields to planned_events table
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE planned_events ADD COLUMN isRecurring INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN recurringType TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN recurringInterval INTEGER NOT NULL DEFAULT 1")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN recurringEndDate TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE planned_events ADD COLUMN recurringDaysOfWeek TEXT NOT NULL DEFAULT ''")
            }
        }

        // MIGRATION 11->12: Add barometer fields to metrics table
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE metrics ADD COLUMN pressure REAL")
                database.execSQL("ALTER TABLE metrics ADD COLUMN pressureAccuracy INTEGER")
                database.execSQL("ALTER TABLE metrics ADD COLUMN altitudeFromPressure REAL")
                database.execSQL("ALTER TABLE metrics ADD COLUMN seaLevelPressure REAL")
            }
        }

        // MIGRATION 12->13: Fix Event table userId data type consistency
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Fix Event table userId data type from Long to Int
                database.execSQL("""
                    CREATE TABLE events_new (
                        eventId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        userId INTEGER NOT NULL,
                        eventName TEXT NOT NULL,
                        eventDate TEXT NOT NULL,
                        artOfSport TEXT NOT NULL,
                        comment TEXT NOT NULL,
                        FOREIGN KEY (userId) REFERENCES User(userId) ON DELETE CASCADE
                    )
                """)

                // Copy data (cast Long to Int if events table exists and has data)
                try {
                    database.execSQL("""
                        INSERT INTO events_new (eventId, userId, eventName, eventDate, artOfSport, comment)
                        SELECT eventId, CAST(userId AS INTEGER), eventName, eventDate, artOfSport, comment
                        FROM events
                    """)
                } catch (e: Exception) {
                    // If events table doesn't exist or is empty, that's okay
                }

                database.execSQL("DROP TABLE IF EXISTS events")
                database.execSQL("ALTER TABLE events_new RENAME TO events")
            }
        }

        // ✅ NEW MIGRATION 13->14: Fix lap_times table schema completely
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 13->14 for lap_times table")

                try {
                    // Step 1: Backup existing data if table exists
                    val backupData = mutableListOf<Array<Any?>>()

                    try {
                        val cursor = database.query("SELECT * FROM lap_times ORDER BY id")
                        while (cursor.moveToNext()) {
                            val rowData = arrayOfNulls<Any>(7)
                            rowData[0] = if (cursor.isNull(0)) null else cursor.getLong(0)  // id
                            rowData[1] = if (cursor.isNull(1)) "" else cursor.getString(1)   // sessionId
                            rowData[2] = if (cursor.isNull(2)) 0 else cursor.getInt(2)      // eventId
                            rowData[3] = if (cursor.isNull(3)) 0 else cursor.getInt(3)      // lapNumber
                            rowData[4] = if (cursor.isNull(4)) 0 else cursor.getLong(4)     // startTime
                            rowData[5] = if (cursor.isNull(5)) 0 else cursor.getLong(5)     // endTime
                            rowData[6] = if (cursor.isNull(6)) 0.0 else cursor.getDouble(6) // distance
                            backupData.add(rowData)
                        }
                        cursor.close()
                        Log.d(TAG, "Backed up ${backupData.size} lap_times records")
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not backup lap_times data (table might not exist): ${e.message}")
                    }

                    // Step 2: Drop existing table and indices
                    database.execSQL("DROP INDEX IF EXISTS index_lap_times_sessionId")
                    database.execSQL("DROP INDEX IF EXISTS index_lap_times_eventId")
                    database.execSQL("DROP TABLE IF EXISTS lap_times")

                    // Step 3: Create the table exactly as Room expects it
                    database.execSQL("""
                        CREATE TABLE lap_times (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            sessionId TEXT NOT NULL,
                            eventId INTEGER NOT NULL,
                            lapNumber INTEGER NOT NULL,
                            startTime INTEGER NOT NULL,
                            endTime INTEGER NOT NULL,
                            distance REAL NOT NULL
                        )
                    """)

                    // Step 4: Create indices exactly as Room expects
                    database.execSQL("""
                        CREATE INDEX index_lap_times_sessionId ON lap_times(sessionId)
                    """)

                    database.execSQL("""
                        CREATE INDEX index_lap_times_eventId ON lap_times(eventId)
                    """)

                    // Step 5: Restore backed up data
                    if (backupData.isNotEmpty()) {
                        Log.d(TAG, "Restoring ${backupData.size} lap_times records")
                        database.beginTransaction()
                        try {
                            backupData.forEach { row ->
                                database.execSQL("""
                                    INSERT INTO lap_times (sessionId, eventId, lapNumber, startTime, endTime, distance)
                                    VALUES (?, ?, ?, ?, ?, ?)
                                """, arrayOf(
                                    row[1] ?: "",      // sessionId
                                    row[2] ?: 0,       // eventId
                                    row[3] ?: 0,       // lapNumber
                                    row[4] ?: 0L,      // startTime
                                    row[5] ?: 0L,      // endTime
                                    row[6] ?: 0.0      // distance
                                ))
                            }
                            database.setTransactionSuccessful()
                            Log.d(TAG, "Successfully restored all lap_times data")
                        } catch (e: Exception) {
                            Log.e(TAG, "Error restoring lap_times data: ${e.message}", e)
                        } finally {
                            database.endTransaction()
                        }
                    }

                    Log.d(TAG, "Migration 13->14 completed successfully")

                } catch (e: Exception) {
                    Log.e(TAG, "Critical error in migration 13->14, creating clean lap_times table", e)

                    // If anything fails catastrophically, just create a clean table
                    try {
                        database.execSQL("DROP INDEX IF EXISTS index_lap_times_sessionId")
                        database.execSQL("DROP INDEX IF EXISTS index_lap_times_eventId")
                        database.execSQL("DROP TABLE IF EXISTS lap_times")

                        database.execSQL("""
                            CREATE TABLE lap_times (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                sessionId TEXT NOT NULL,
                                eventId INTEGER NOT NULL,
                                lapNumber INTEGER NOT NULL,
                                startTime INTEGER NOT NULL,
                                endTime INTEGER NOT NULL,
                                distance REAL NOT NULL
                            )
                        """)

                        database.execSQL("CREATE INDEX index_lap_times_sessionId ON lap_times(sessionId)")
                        database.execSQL("CREATE INDEX index_lap_times_eventId ON lap_times(eventId)")

                        Log.d(TAG, "Created clean lap_times table as fallback")
                    } catch (fallbackError: Exception) {
                        Log.e(TAG, "Even fallback table creation failed", fallbackError)
                        throw fallbackError
                    }
                }
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 14->15 - cleaning up lap_times table")

                try {
                    // This migration does nothing to the table structure since it should already be correct
                    // We're just bumping the version to reset the schema validation
                    Log.d(TAG, "Migration 14->15 completed - no changes needed")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 14->15", e)
                    throw e
                }
            }
        }

        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 15->16 - adding waypoints table")

                try {
                    // Create waypoints table
                    database.execSQL("""
                        CREATE TABLE waypoints (
                            waypointId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            eventId INTEGER NOT NULL,
                            latitude REAL NOT NULL,
                            longitude REAL NOT NULL,
                            name TEXT NOT NULL,
                            description TEXT,
                            elevation REAL,
                            FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                        )
                    """)

                    // Create index for foreign key
                    database.execSQL("""
                        CREATE INDEX index_waypoints_eventId ON waypoints(eventId)
                    """)

                    Log.d(TAG, "Migration 15->16 completed - waypoints table created")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 15->16", e)
                    throw e
                }
            }
        }

        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 16->17 - adding slope field to metrics table")

                try {
                    // Add slope column to metrics table for real-time slope calculation
                    database.execSQL("ALTER TABLE metrics ADD COLUMN slope REAL NOT NULL DEFAULT 0.0")

                    Log.d(TAG, "Migration 16->17 completed - slope field added to metrics table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 16->17", e)
                    throw e
                }
            }
        }

        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 17->18 - adding upload tracking fields to events table")

                try {
                    // Add upload tracking columns to events table
                    database.execSQL("ALTER TABLE events ADD COLUMN sessionId TEXT")
                    database.execSQL("ALTER TABLE events ADD COLUMN isUploaded INTEGER NOT NULL DEFAULT 0")
                    database.execSQL("ALTER TABLE events ADD COLUMN uploadedAt INTEGER")

                    Log.d(TAG, "Migration 17->18 completed - upload tracking fields added to events table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 17->18", e)
                    throw e
                }
            }
        }

        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 18->19 - adding location geocoding fields to events table")

                try {
                    // Add location geocoding columns to events table
                    database.execSQL("ALTER TABLE events ADD COLUMN startCity TEXT")
                    database.execSQL("ALTER TABLE events ADD COLUMN startCountry TEXT")
                    database.execSQL("ALTER TABLE events ADD COLUMN endCity TEXT")
                    database.execSQL("ALTER TABLE events ADD COLUMN endCountry TEXT")

                    Log.d(TAG, "Migration 18->19 completed - location geocoding fields added to events table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 18->19", e)
                    throw e
                }
            }
        }

        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 19->20 - adding full address fields to events table")

                try {
                    // Add full address columns to events table
                    database.execSQL("ALTER TABLE events ADD COLUMN startAddress TEXT")
                    database.execSQL("ALTER TABLE events ADD COLUMN endAddress TEXT")

                    Log.d(TAG, "Migration 19->20 completed - full address fields added to events table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 19->20", e)
                    throw e
                }
            }
        }

        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 20->21 - adding event_media table")

                try {
                    // Create event_media table for storing media attachments
                    database.execSQL("""
                        CREATE TABLE IF NOT EXISTS event_media (
                            mediaId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            eventId INTEGER NOT NULL,
                            mediaUuid TEXT NOT NULL,
                            mediaType TEXT NOT NULL,
                            fileExtension TEXT NOT NULL,
                            thumbnailUrl TEXT,
                            fullUrl TEXT,
                            localThumbnailPath TEXT,
                            caption TEXT,
                            sortOrder INTEGER NOT NULL DEFAULT 0,
                            isUploaded INTEGER NOT NULL DEFAULT 0,
                            localFilePath TEXT,
                            fileSizeBytes INTEGER NOT NULL DEFAULT 0,
                            createdAt INTEGER NOT NULL DEFAULT 0,
                            FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                        )
                    """)

                    // Create indices
                    database.execSQL("CREATE INDEX IF NOT EXISTS index_event_media_eventId ON event_media(eventId)")
                    database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_event_media_mediaUuid ON event_media(mediaUuid)")

                    Log.d(TAG, "Migration 20->21 completed - event_media table created")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 20->21", e)
                    throw e
                }
            }
        }

        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 21->22 - adding discipline_transitions table")

                try {
                    database.execSQL("""
                        CREATE TABLE IF NOT EXISTS discipline_transitions (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            eventId INTEGER NOT NULL,
                            sessionId TEXT NOT NULL,
                            disciplineName TEXT NOT NULL,
                            transitionNumber INTEGER NOT NULL,
                            timestamp INTEGER NOT NULL
                        )
                    """)

                    database.execSQL("CREATE INDEX IF NOT EXISTS index_discipline_transitions_eventId ON discipline_transitions(eventId)")
                    database.execSQL("CREATE INDEX IF NOT EXISTS index_discipline_transitions_sessionId ON discipline_transitions(sessionId)")

                    Log.d(TAG, "Migration 21->22 completed - discipline_transitions table created")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 21->22", e)
                    throw e
                }
            }
        }

        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 22->23 - adding backyardLap column to locations")
                try {
                    database.execSQL("ALTER TABLE locations ADD COLUMN backyardLap INTEGER NOT NULL DEFAULT 0")
                    Log.d(TAG, "Migration 22->23 completed - backyardLap column added")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 22->23", e)
                    throw e
                }
            }
        }

        private val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 23->24 - adding waypoint_photos table")
                try {
                    database.execSQL("""
                        CREATE TABLE waypoint_photos (
                            photoId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            waypointId INTEGER NOT NULL,
                            photoPath TEXT NOT NULL,
                            FOREIGN KEY(waypointId) REFERENCES waypoints(waypointId) ON DELETE CASCADE
                        )
                    """)
                    database.execSQL("CREATE INDEX index_waypoint_photos_waypointId ON waypoint_photos(waypointId)")
                    Log.d(TAG, "Migration 23->24 completed - waypoint_photos table created")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 23->24", e)
                    throw e
                }
            }
        }

        private val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 24->25 - adding event_source column to events table")
                try {
                    database.execSQL("ALTER TABLE events ADD COLUMN eventSource TEXT")
                    Log.d(TAG, "Migration 24->25 completed - event_source column added")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 24->25", e)
                    throw e
                }
            }
        }

        // Migration 25->26: Recreate events table to guarantee eventSource is nullable TEXT.
        // Needed because the first build of v8.22 mistakenly added it as NOT NULL DEFAULT 'recorded',
        // which causes a Room schema-validation failure on devices that had that intermediate build.
        private val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 25->26 - fixing eventSource nullability in events table")
                try {
                    database.execSQL("""
                        CREATE TABLE events_new (
                            eventId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            userId INTEGER NOT NULL,
                            eventName TEXT NOT NULL,
                            eventDate TEXT NOT NULL,
                            artOfSport TEXT NOT NULL,
                            comment TEXT NOT NULL,
                            sessionId TEXT,
                            isUploaded INTEGER NOT NULL DEFAULT 0,
                            uploadedAt INTEGER,
                            startCity TEXT,
                            startCountry TEXT,
                            endCity TEXT,
                            endCountry TEXT,
                            startAddress TEXT,
                            endAddress TEXT,
                            eventSource TEXT,
                            FOREIGN KEY(userId) REFERENCES User(userId) ON DELETE CASCADE
                        )
                    """)
                    database.execSQL("""
                        INSERT INTO events_new (eventId, userId, eventName, eventDate, artOfSport, comment,
                            sessionId, isUploaded, uploadedAt, startCity, startCountry, endCity, endCountry,
                            startAddress, endAddress, eventSource)
                        SELECT eventId, userId, eventName, eventDate, artOfSport, comment,
                            sessionId, isUploaded, uploadedAt, startCity, startCountry, endCity, endCountry,
                            startAddress, endAddress, eventSource
                        FROM events
                    """)
                    database.execSQL("DROP TABLE events")
                    database.execSQL("ALTER TABLE events_new RENAME TO events")
                    Log.d(TAG, "Migration 25->26 completed - eventSource is now nullable TEXT")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 25->26", e)
                    throw e
                }
            }
        }

        private val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 26->27 - adding bmi column to User table")
                try {
                    database.execSQL("ALTER TABLE User ADD COLUMN bmi REAL NOT NULL DEFAULT 0")
                    Log.d(TAG, "Migration 26->27 completed - bmi column added to User table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 26->27", e)
                    throw e
                }
            }
        }

        private val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 27->28 - adding plannedEventEndDate column to planned_events table")
                try {
                    database.execSQL("ALTER TABLE planned_events ADD COLUMN plannedEventEndDate TEXT NOT NULL DEFAULT ''")
                    Log.d(TAG, "Migration 27->28 completed - plannedEventEndDate column added to planned_events table")
                } catch (e: Exception) {
                    Log.e(TAG, "Error in migration 27->28", e)
                    throw e
                }
            }
        }

        private val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(database: SupportSQLiteDatabase) {
                Log.d(TAG, "Starting migration 28->29 - adding structured sport metadata")
                database.execSQL("ALTER TABLE events ADD COLUMN sportFamily TEXT")
                database.execSQL("ALTER TABLE events ADD COLUMN discipline TEXT")
                database.execSQL("ALTER TABLE events ADD COLUMN eventFormat TEXT")

                database.execSQL(
                    """
                    UPDATE events SET sportFamily = CASE
                        WHEN LOWER(REPLACE(artOfSport, '-', ' ')) IN
                            ('running', 'run', 'road running', 'trail running', 'orienteering',
                             'halfmarathon', 'half marathon', 'marathon', 'ultramarathon',
                             'ultra marathon', 'ultra', 'backyard ultra', 'wings for life run')
                            THEN 'Running'
                        WHEN artOfSport IN ('Gravel Bike', 'E-Bike', 'Racing Bicycle', 'Mountain Bike') THEN 'Cycling'
                        WHEN artOfSport IN ('Swimming - Open Water', 'Kayaking', 'Canoeing', 'Stand Up Paddleboarding') THEN 'Water Sports'
                        WHEN artOfSport IN ('Ski', 'Snowboard', 'Cross Country Skiing', 'Ski Touring', 'Biathlon', 'Sledding', 'Snowshoeing', 'Ice Hockey') THEN 'Winter Sport'
                        WHEN artOfSport = 'Inline Skating' THEN 'Skating'
                        WHEN artOfSport IN ('Nordic Walking', 'Urban Walking') THEN 'Walking'
                        WHEN artOfSport IN ('Mountain Hiking', 'Forest Hiking') THEN 'Hiking'
                        WHEN artOfSport IN ('Car', 'Motorcycle') THEN 'Motorsport'
                        WHEN artOfSport IN ('Triathlon', 'Duathlon', 'Ultratriathlon') THEN 'Multisport Race'
                        WHEN artOfSport = 'Lactate Threshold (30min TT)' THEN 'Fitness Test'
                        ELSE artOfSport
                    END
                    """.trimIndent()
                )
                database.execSQL(
                    """
                    UPDATE events SET discipline = CASE
                        WHEN LOWER(REPLACE(artOfSport, '-', ' ')) IN ('halfmarathon', 'half marathon', 'marathon', 'road running') THEN 'Road Running'
                        WHEN LOWER(REPLACE(artOfSport, '-', ' ')) = 'trail running' THEN 'Trail Running'
                        WHEN LOWER(artOfSport) = 'orienteering' THEN 'Orienteering'
                        WHEN sportFamily != artOfSport AND LOWER(REPLACE(artOfSport, '-', ' ')) NOT IN
                            ('halfmarathon', 'half marathon', 'marathon', 'ultramarathon', 'ultra marathon',
                             'ultra', 'backyard ultra', 'wings for life run') THEN artOfSport
                        ELSE NULL
                    END
                    """.trimIndent()
                )
                database.execSQL(
                    """
                    UPDATE events SET eventFormat = CASE
                        WHEN LOWER(REPLACE(artOfSport, '-', ' ')) IN ('halfmarathon', 'half marathon') THEN 'Half marathon'
                        WHEN LOWER(artOfSport) = 'marathon' THEN 'Marathon'
                        WHEN LOWER(REPLACE(artOfSport, '-', ' ')) IN ('ultramarathon', 'ultra marathon', 'ultra') THEN 'Ultramarathon (other)'
                        WHEN LOWER(artOfSport) = 'backyard ultra' THEN 'Backyard Ultra'
                        WHEN LOWER(artOfSport) = 'wings for life run' THEN 'Wings for Life Run'
                        ELSE NULL
                    END
                    """.trimIndent()
                )
                Log.d(TAG, "Migration 28->29 completed")
            }
        }

        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS stage_groups (stageGroupId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL)")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_stage_groups_name ON stage_groups(name)")
                database.execSQL("ALTER TABLE events ADD COLUMN stageGroupId INTEGER")
                database.execSQL("ALTER TABLE events ADD COLUMN stageOrder INTEGER")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_events_stageGroupId ON events(stageGroupId)")
            }
        }

        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE event_media ADD COLUMN latitude REAL")
                database.execSQL("ALTER TABLE event_media ADD COLUMN longitude REAL")
            }
        }

        private val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE planned_events ADD COLUMN annualRepeatYears INTEGER NOT NULL DEFAULT 1")
            }
        }

        private val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("""
                    CREATE TABLE planned_event_sync (
                        plannedEventId INTEGER NOT NULL PRIMARY KEY,
                        serverUrl TEXT, remoteId INTEGER,
                        name TEXT NOT NULL, date TEXT NOT NULL, country TEXT NOT NULL, city TEXT NOT NULL,
                        FOREIGN KEY(plannedEventId) REFERENCES planned_events(plannedEventId) ON DELETE CASCADE
                    )
                """)
                // Older versions never stored server IDs. Keep the original lookup fields
                // even if the user edits the event several times before the first upload.
                database.execSQL("""
                    INSERT INTO planned_event_sync (plannedEventId, name, date, country, city)
                    SELECT plannedEventId, plannedEventName, plannedEventDate, plannedEventCountry, plannedEventCity
                    FROM planned_events
                """)
            }
        }

        private val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE event_media ADD COLUMN videoRecordedAtMillis INTEGER")
                database.execSQL("ALTER TABLE event_media ADD COLUMN locationEstimated INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Unknown upgrade/downgrade paths must fail without deleting saved recordings.
        internal fun buildDatabase(context: Context, databaseName: String = "fitness_tracker.db"): FitnessTrackerDatabase =
                    Room.databaseBuilder(
                        context.applicationContext,
                        FitnessTrackerDatabase::class.java,
                        databaseName
                    )
                        .addMigrations(
                            MIGRATION_1_2,
                            MIGRATION_3_4,
                            MIGRATION_4_5,
                            MIGRATION_5_6,
                            MIGRATION_6_7,
                            MIGRATION_7_8,
                            MIGRATION_8_9,
                            MIGRATION_9_10,
                            MIGRATION_10_11,
                            MIGRATION_11_12,
                            MIGRATION_12_13,
                            MIGRATION_13_14,
                            MIGRATION_14_15,
                            MIGRATION_15_16,
                            MIGRATION_16_17,
                            MIGRATION_17_18,
                            MIGRATION_18_19,
                            MIGRATION_19_20,
                            MIGRATION_20_21,
                            MIGRATION_21_22,
                            MIGRATION_22_23,
                            MIGRATION_23_24,
                            MIGRATION_24_25,
                            MIGRATION_25_26,
                            MIGRATION_26_27,
                            MIGRATION_27_28,
                            MIGRATION_28_29,
                            MIGRATION_29_30,
                            MIGRATION_30_31,
                            MIGRATION_31_32,
                            MIGRATION_32_33,
                            MIGRATION_33_34
                        )
                        .addCallback(object : RoomDatabase.Callback() {
                            override fun onCreate(db: SupportSQLiteDatabase) {
                                super.onCreate(db)
                                Log.d(TAG, "Database created successfully")
                                verifyDatabaseIntegrity(db)
                            }

                            override fun onOpen(db: SupportSQLiteDatabase) {
                                super.onOpen(db)
                                Log.d(TAG, "Database opened successfully")
                                verifyDatabaseIntegrity(db)
                            }
                        })
                        .build()

        fun getInstance(context: Context): FitnessTrackerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: try {
                    Log.d(TAG, "Creating database instance")
                    buildDatabase(context)
                        .also {
                            INSTANCE = it
                            Log.d(TAG, "Database instance created and cached")
                        }
                } catch (e: Exception) {
                    Log.e(TAG, "Error creating database instance", e)
                    throw e
                }
            }
        }

        private fun verifyDatabaseIntegrity(db: SupportSQLiteDatabase) {
            try {
                Log.d(TAG, "Verifying database integrity...")
                
                // Check if main tables exist and have data
                val eventsCount = db.query("SELECT COUNT(*) FROM events").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                
                val metricsCount = db.query("SELECT COUNT(*) FROM metrics").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                
                val locationsCount = db.query("SELECT COUNT(*) FROM locations").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                
                Log.d(TAG, "Database integrity check:")
                Log.d(TAG, "  Events: $eventsCount")
                Log.d(TAG, "  Metrics: $metricsCount") 
                Log.d(TAG, "  Locations: $locationsCount")
                
                if (eventsCount == 0) {
                    Log.w(TAG, "WARNING: No events found in database after migration!")
                    Log.w(TAG, "This could indicate data loss during migration.")
                    Log.w(TAG, "Check for database backup files or consider data recovery.")
                }
                
                // Verify waypoints table exists (should be created in migration 15->16)
                val waypointsTableExists = try {
                    db.query("SELECT COUNT(*) FROM waypoints LIMIT 1").use { cursor ->
                        cursor.moveToFirst()
                        true
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Waypoints table doesn't exist: ${e.message}")
                    false
                }
                
                if (!waypointsTableExists) {
                    Log.w(TAG, "Waypoints table missing - attempting to create it")
                    try {
                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS waypoints (
                                waypointId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                eventId INTEGER NOT NULL,
                                latitude REAL NOT NULL,
                                longitude REAL NOT NULL,
                                name TEXT NOT NULL,
                                description TEXT,
                                elevation REAL,
                                FOREIGN KEY (eventId) REFERENCES events(eventId) ON DELETE CASCADE
                            )
                        """)
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_waypoints_eventId ON waypoints(eventId)")
                        Log.d(TAG, "Waypoints table created successfully")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to create waypoints table: ${e.message}")
                    }
                }
                
                Log.d(TAG, "Database integrity verification completed")
                
            } catch (e: Exception) {
                Log.e(TAG, "Error verifying database integrity: ${e.message}", e)
            }
        }

        /**
         * Attempt to recover database from a potential destructive migration
         * This should be called manually if the user reports data loss
         */
        suspend fun attemptDatabaseRecovery(context: Context): Boolean {
            try {
                Log.d(TAG, "Attempting database recovery...")
                
                // Check if there's a backup file
                val dbDir = context.getDatabasePath("fitness_tracker.db").parentFile
                val backupFiles = dbDir?.listFiles { _, name ->
                    name.startsWith("fitness_tracker") && (name.endsWith(".db-wal") || name.endsWith(".db-shm"))
                }
                
                if (backupFiles?.isNotEmpty() == true) {
                    Log.d(TAG, "Found potential backup files: ${backupFiles.map { it.name }}")
                    Log.d(TAG, "Manual recovery may be possible - consult Android database recovery guides")
                }
                
                // Force close current instance
                INSTANCE?.close()
                INSTANCE = null
                
                // Try to reinitialize
                val newInstance = getInstance(context)
                
                // Verify the new instance has data
                val eventCount = newInstance.eventDao().getEventCount()
                Log.d(TAG, "After recovery attempt - event count: $eventCount")
                
                return eventCount > 0
                
            } catch (e: Exception) {
                Log.e(TAG, "Database recovery failed: ${e.message}", e)
                return false
            }
        }
    }
}

package at.co.netconsulting.geotracker.sync

import android.content.Context
import android.util.Log
import at.co.netconsulting.geotracker.domain.Event
import at.co.netconsulting.geotracker.domain.EventMedia
import at.co.netconsulting.geotracker.domain.FitnessTrackerDatabase
import at.co.netconsulting.geotracker.tools.MediaLocation
import at.co.netconsulting.geotracker.tools.MediaLocationExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * REST API client for GeoTracker Flask API
 * Handles session CRUD operations via REST API
 */
class GeoTrackerApiClient(private val context: Context) {

    companion object {
        private const val TAG = "GeoTrackerApiClient"
        private const val TIMEOUT_SECONDS = 60L

        internal fun formatUploadTimestamp(epochMillis: Long): String =
            Instant.ofEpochMilli(epochMillis).toString()

        internal fun resolveUploadStartDateTime(
            eventDate: String,
            metricTimestamps: Iterable<Long>
        ): String {
            val firstRecordedTimestamp = metricTimestamps
                .filter { it > 0L }
                .minOrNull()

            return firstRecordedTimestamp?.let(::formatUploadTimestamp)
                ?: "${eventDate}T00:00:00Z"
        }
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val database = FitnessTrackerDatabase.getInstance(context)

    data class ApiResponse(
        val success: Boolean,
        val message: String? = null,
        val data: JSONObject? = null,
        val sessionId: String? = null
    )

    private fun getApiBaseUrl(): String? {
        val sharedPreferences = context.getSharedPreferences("UserSettings", Context.MODE_PRIVATE)
        val serverAddress = sharedPreferences.getString("websocketserver", "") ?: ""
        return if (serverAddress.isNotBlank()) {
            "https://$serverAddress/api"
        } else {
            null
        }
    }

    private fun getUserPreferences(): Triple<String, String, String> {
        val sharedPreferences = context.getSharedPreferences("UserSettings", Context.MODE_PRIVATE)
        val firstname = sharedPreferences.getString("firstname", "") ?: ""
        val lastname = sharedPreferences.getString("lastname", "") ?: ""
        val birthdate = sharedPreferences.getString("birthdate", "") ?: ""
        return Triple(firstname, lastname, birthdate)
    }

    data class FindSessionResult(
        val found: Boolean,
        val sessionId: String? = null,
        val eventName: String? = null,
        val sportType: String? = null
    )

    // Data classes for download functionality
    data class RemoteSessionSummary(
        val sessionId: String,
        val eventName: String?,
        val sportType: String?,
        val startDateTime: String?,
        val gpsPointCount: Int,
        val startCity: String?,
        val startCountry: String?,
        val isRecording: Boolean = false,
        val firstname: String? = null,
        val lastname: String? = null
    )

    data class FullSessionData(
        val sessionId: String,
        val eventName: String?,
        val sportType: String?,
        val sportFamily: String?,
        val discipline: String?,
        val eventFormat: String?,
        val comment: String?,
        val startDateTime: String?,
        val startCity: String?,
        val startCountry: String?,
        val startAddress: String?,
        val endCity: String?,
        val endCountry: String?,
        val endAddress: String?,
        val gpsPoints: List<GpsPointData>,
        val lapTimes: List<LapTimeData>
    )

    data class GpsPointData(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double?,
        val receivedAt: String?,
        val currentSpeed: Float?,
        val distance: Double?,
        val heartRate: Int?,
        val lap: Int,
        val pressure: Float?,
        val pressureAccuracy: Int?,
        val altitudeFromPressure: Float?,
        val seaLevelPressure: Float?,
        val slope: Double?,
        val temperature: Float?,
        val cumulativeElevationGain: Float?,
        // GPS Signal Quality fields
        val horizontalAccuracy: Float?,
        val verticalAccuracyMeters: Float?,
        val numberOfSatellites: Int?,
        val usedNumberOfSatellites: Int?,
        val speedAccuracyMetersPerSecond: Float?,
        // Weather Condition fields
        val windSpeed: Float?,
        val windDirection: Int?,
        val humidity: Int?,
        val weatherCode: Int?
    )

    data class LapTimeData(
        val lapNumber: Int,
        val startTime: Long,
        val endTime: Long,
        val distance: Double
    )

    /**
     * Find a session by date and user info
     */
    suspend fun findSessionByDateAndUser(
        eventDate: String,
        firstname: String,
        lastname: String? = null,
        birthdate: String? = null,
        eventName: String? = null,
        sportType: String? = null
    ): Result<FindSessionResult> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val urlBuilder = "$baseUrl/sessions/find".toHttpUrl().newBuilder()
                .addQueryParameter("date", eventDate)
                .addQueryParameter("firstname", firstname)
            lastname?.takeIf { it.isNotBlank() }?.let {
                urlBuilder.addQueryParameter("lastname", it)
            }
            birthdate?.takeIf { it.isNotBlank() }?.let {
                urlBuilder.addQueryParameter("birthdate", it)
            }
            eventName?.let { urlBuilder.addQueryParameter("event_name", it) }
            sportType?.let { urlBuilder.addQueryParameter("sport_type", it) }

            val request = Request.Builder()
                .url(urlBuilder.build())
                .get()
                .build()

            Log.d(TAG, "Finding session by date: $eventDate, user: $firstname")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val data = json.optJSONObject("data")
                val found = data?.optBoolean("found", false) ?: false
                val sessionId = data?.optString("session_id")?.takeIf { it.isNotBlank() && it != "null" }
                val eventName = data?.optString("event_name")?.takeIf { it.isNotBlank() && it != "null" }
                val sportType = data?.optString("sport_type")?.takeIf { it.isNotBlank() && it != "null" }

                Log.d(TAG, "Find session result: found=$found, sessionId=$sessionId")
                Result.success(FindSessionResult(found, sessionId, eventName, sportType))
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Find session failed: ${response.code} - $errorBody")
                Result.failure(Exception("API error: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding session", e)
            Result.failure(e)
        }
    }

    /**
     * Check if a session exists on the remote server
     */
    suspend fun sessionExists(sessionId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId/exists")
                .get()
                .build()

            Log.d(TAG, "Checking if session exists: $sessionId")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val exists = json.optJSONObject("data")?.optBoolean("exists", false) ?: false
                Log.d(TAG, "Session $sessionId exists: $exists")
                Result.success(exists)
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Session exists check failed: ${response.code} - $errorBody")
                Result.failure(Exception("API error: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking session existence", e)
            Result.failure(e)
        }
    }

    /**
     * Update session metadata on the remote server
     */
    suspend fun updateSession(
        sessionId: String,
        eventName: String?,
        sportType: String?,
        sportFamily: String? = null,
        discipline: String? = null,
        eventFormat: String? = null,
        comment: String? = null
    ): Result<ApiResponse> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val jsonBody = JSONObject().apply {
                eventName?.let { put("event_name", it) }
                sportType?.let { put("sport_type", it) }
                put("sport_family", sportFamily ?: JSONObject.NULL)
                put("discipline", discipline ?: JSONObject.NULL)
                put("event_format", eventFormat ?: JSONObject.NULL)
                comment?.let { put("comment", it) }
            }

            val requestBody = jsonBody.toString()
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId")
                .put(requestBody)
                .build()

            Log.d(TAG, "Updating session: $sessionId with data: $jsonBody")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val success = json.optBoolean("success", false)
                val message = json.optString("message", "Session updated")
                Log.d(TAG, "Session update successful: $message")
                Result.success(ApiResponse(success = success, message = message, data = json.optJSONObject("data")))
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Session update failed: ${response.code} - $errorBody")
                val errorJson = try { JSONObject(errorBody) } catch (e: Exception) { JSONObject() }
                val errorMessage = errorJson.optString("error", "Update failed: ${response.code}")
                Result.failure(Exception(errorMessage))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating session", e)
            Result.failure(e)
        }
    }

    /**
     * Create a new session on the remote server (upload full session with GPS data)
     */
    suspend fun createSession(event: Event): Result<ApiResponse> {
        val sessionId = event.sessionId ?: generateSessionId(event)
        return uploadSession(event, sessionId, replaceExisting = false)
    }

    /**
     * Replace all remotely recorded GPS and lap data with the complete local copy.
     */
    suspend fun replaceSession(event: Event, sessionId: String): Result<ApiResponse> {
        return uploadSession(event, sessionId, replaceExisting = true)
    }

    private suspend fun uploadSession(
        event: Event,
        sessionId: String,
        replaceExisting: Boolean
    ): Result<ApiResponse> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            // Gather all data for this event
            val locations = database.locationDao().getLocationsByEventId(event.eventId)
            val metrics = database.metricDao().getMetricsByEventId(event.eventId)
            val lapTimes = database.lapTimeDao().getLapTimesByEvent(event.eventId)

            if (locations.isEmpty() || metrics.isEmpty()) {
                return@withContext Result.failure(Exception("Event has no location or metrics data to upload"))
            }

            val uploadLocations = locationsForUpload(locations)
            val skippedLocations = locations.size - uploadLocations.size
            if (skippedLocations > 0) {
                Log.w(TAG, "Omitting $skippedLocations missing GPS placeholders from event ${event.eventId}")
            }

            Log.d(
                TAG,
                "${if (replaceExisting) "Replacing" else "Creating"} session with ${uploadLocations.size} GPS points"
            )

            // Get user preferences
            val (firstname, lastname, birthdate) = getUserPreferences()

            // Build GPS points array
            val gpsPointsArray = JSONArray()

            uploadLocations.forEach { (index, location) ->
                val metric = metrics.getOrNull(index)
                val point = JSONObject().apply {
                    put("latitude", location.latitude)
                    put("longitude", location.longitude)
                    put("altitude", location.altitude)
                    put("horizontal_accuracy", 0.0)
                    put("vertical_accuracy_meters", 0.0)
                    put("number_of_satellites", 0)
                    put("used_number_of_satellites", 0)

                    if (metric != null) {
                        put("received_at", formatUploadTimestamp(metric.timeInMilliseconds))
                        put("current_speed", metric.speed)
                        put("average_speed", metric.speed)
                        put("max_speed", metric.speed)
                        put("moving_average_speed", metric.speed)
                        put("speed", metric.speed)
                        put("distance", metric.distance)
                        put("covered_distance", metric.distance)
                        put("cumulative_elevation_gain", metric.elevationGain)
                        put("heart_rate", metric.heartRate)
                        metric.cadence?.let { put("cadence", it.coerceIn(0, 254)) }
                        put("lap", metric.lap)
                        metric.pressure?.takeIf { it > 0f }
                            ?.let { put("pressure", it) }
                        put("pressure_accuracy", metric.pressureAccuracy ?: 0)
                        put("altitude_from_pressure", metric.altitudeFromPressure ?: 0.0)
                        put("sea_level_pressure", metric.seaLevelPressure ?: 0.0)
                        put("slope", metric.slope)
                        put("average_slope", metric.slope)
                        metric.temperature?.let { put("temperature", it.toDouble()) }
                    } else {
                        put("current_speed", 0.0)
                        put("average_speed", 0.0)
                        put("max_speed", 0.0)
                        put("moving_average_speed", 0.0)
                        put("distance", 0.0)
                        put("lap", 1)
                    }
                }
                gpsPointsArray.put(point)
            }

            // Build lap times array
            val lapTimesArray = JSONArray()
            lapTimes.forEach { lapTime ->
                val lap = JSONObject().apply {
                    put("lap_number", lapTime.lapNumber)
                    put("start_time", lapTime.startTime)
                    put("end_time", lapTime.endTime)
                    put("distance", lapTime.distance)
                }
                lapTimesArray.put(lap)
            }

            // Build the full session JSON
            val jsonBody = JSONObject().apply {
                put("session_id", sessionId)
                put("firstname", firstname)
                put("lastname", lastname)
                put("birthdate", birthdate)
                put("event_name", event.eventName)
                put("sport_type", event.artOfSport)
                event.sportFamily?.let { put("sport_family", it) }
                event.discipline?.let { put("discipline", it) }
                event.eventFormat?.let { put("event_format", it) }
                put("comment", event.comment)
                put(
                    "start_date_time",
                    resolveUploadStartDateTime(
                        eventDate = event.eventDate,
                        metricTimestamps = metrics.map { it.timeInMilliseconds }
                    )
                )
                put("gps_points", gpsPointsArray)
                if (lapTimesArray.length() > 0) {
                    put("lap_times", lapTimesArray)
                }
                // Location geocoding fields
                event.startCity?.let { put("start_city", it) }
                event.startCountry?.let { put("start_country", it) }
                event.startAddress?.let { put("start_address", it) }
                event.endCity?.let { put("end_city", it) }
                event.endCountry?.let { put("end_country", it) }
                event.endAddress?.let { put("end_address", it) }
            }

            val requestBody = jsonBody.toString()
                .toRequestBody("application/json".toMediaType())

            val requestBuilder = Request.Builder().url(
                if (replaceExisting) {
                    "$baseUrl/sessions/$sessionId/data"
                } else {
                    "$baseUrl/sessions"
                }
            )
            val request = if (replaceExisting) {
                requestBuilder.put(requestBody).build()
            } else {
                requestBuilder.post(requestBody).build()
            }

            Log.d(
                TAG,
                "${if (replaceExisting) "Replacing" else "Creating"} session: " +
                    "$sessionId with ${gpsPointsArray.length()} GPS points"
            )

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val success = json.optBoolean("success", false)
                val defaultMessage = if (replaceExisting) "Session data replaced" else "Session created"
                val message = json.optString("message", defaultMessage)
                Log.d(TAG, "Session upload successful: $message")

                // Update local event with sessionId
                database.eventDao().updateEventUploadStatus(
                    event.eventId,
                    sessionId,
                    true,
                    System.currentTimeMillis()
                )

                Result.success(ApiResponse(success = success, message = message, data = json.optJSONObject("data"), sessionId = sessionId))
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Session upload failed: ${response.code} - $errorBody")
                val errorJson = try { JSONObject(errorBody) } catch (e: Exception) { JSONObject() }
                val operation = if (replaceExisting) "Replace" else "Create"
                val errorMessage = errorJson.optString("error", "$operation failed: ${response.code}")
                Result.failure(Exception(errorMessage))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error uploading session", e)
            Result.failure(e)
        }
    }

    /**
     * Get session details from the remote server
     */
    suspend fun getSession(sessionId: String): Result<ApiResponse> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId")
                .get()
                .build()

            Log.d(TAG, "Getting session: $sessionId")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val success = json.optBoolean("success", false)
                Log.d(TAG, "Session retrieved successfully")
                Result.success(ApiResponse(success = success, data = json.optJSONObject("data")))
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Get session failed: ${response.code} - $errorBody")
                Result.failure(Exception("API error: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting session", e)
            Result.failure(e)
        }
    }

    /**
     * Delete a session from the remote server
     */
    suspend fun deleteSession(sessionId: String): Result<ApiResponse> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId")
                .delete()
                .build()

            Log.d(TAG, "Deleting session: $sessionId")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val success = json.optBoolean("success", false)
                val message = json.optString("message", "Session deleted")
                Log.d(TAG, "Session deleted successfully: $message")
                Result.success(ApiResponse(success = success, message = message))
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Delete session failed: ${response.code} - $errorBody")
                val errorJson = try { JSONObject(errorBody) } catch (e: Exception) { JSONObject() }
                val errorMessage = errorJson.optString("error", "Delete failed: ${response.code}")
                Result.failure(Exception(errorMessage))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting session", e)
            Result.failure(e)
        }
    }

    private fun generateSessionId(event: Event): String {
        val (firstname, _, _) = getUserPreferences()
        val name = firstname.ifBlank { "Unknown" }
        val dateFormatted = event.eventDate.replace("-", "")
        val timeComponent = System.currentTimeMillis()
        val uuid = UUID.randomUUID().toString().replace("-", "").substring(0, 16)
        val randomNumber = (100000..999999).random()
        return "${name}_${dateFormatted}_${timeComponent}_${uuid}_${randomNumber}"
    }

    // ==================== Media API Methods ====================

    /**
     * Data class for media upload result
     */
    data class MediaUploadResult(
        val mediaUuid: String,
        val thumbnailUrl: String?,
        val fullUrl: String?,
        val mediaType: String,
        val fileExtension: String,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val locationEstimated: Boolean = false
    )

    /**
     * Data class for session media info from server
     */
    data class SessionMediaInfo(
        val mediaId: Int,
        val mediaUuid: String,
        val mediaType: String,
        val fileExtension: String,
        val thumbnailUrl: String?,
        val fullUrl: String?,
        val caption: String?,
        val sortOrder: Int,
        val fileSizeBytes: Long,
        val createdAt: String?,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val locationEstimated: Boolean = false
    )

    /**
     * A RequestBody wrapper that reports upload progress via a callback.
     */
    private class CountingRequestBody(
        private val delegate: RequestBody,
        private val onProgress: (bytesWritten: Long, totalBytes: Long) -> Unit
    ) : RequestBody() {
        override fun contentType(): MediaType? = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()

        override fun writeTo(sink: BufferedSink) {
            val totalBytes = contentLength()
            val countingSink = object : okio.ForwardingSink(sink) {
                private var bytesWritten = 0L
                override fun write(source: okio.Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    bytesWritten += byteCount
                    onProgress(bytesWritten, totalBytes)
                }
            }
            val bufferedSink = countingSink.buffer()
            delegate.writeTo(bufferedSink)
            bufferedSink.flush()
        }
    }

    /**
     * Upload media file to server for a session
     */
    suspend fun uploadMedia(
        sessionId: String,
        file: File,
        media: EventMedia,
        caption: String? = null,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null
    ): Result<MediaUploadResult> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            // Determine MIME type
            val mimeType = when (file.extension.lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "heic", "heif" -> "image/heic"
                "mp4" -> "video/mp4"
                "mov" -> "video/quicktime"
                "avi" -> "video/x-msvideo"
                "mkv" -> "video/x-matroska"
                else -> "application/octet-stream"
            }

            val mediaType = media.mediaType
            val storedGps = MediaLocation.from(media.latitude, media.longitude)?.takeUnless { media.locationEstimated }
            val legacyMetadata = if (storedGps == null && media.videoRecordedAtMillis == null) {
                MediaLocationExtractor.extract(file, mediaType)
            } else null
            val mediaLocation = storedGps ?: legacyMetadata?.location
            val recordedAt = media.videoRecordedAtMillis ?: legacyMetadata?.videoRecordedAtMillis
            val fileBody: RequestBody = file.asRequestBody(mimeType.toMediaType())
            val wrappedFileBody = if (onProgress != null) {
                CountingRequestBody(fileBody, onProgress)
            } else {
                fileBody
            }

            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    file.name,
                    wrappedFileBody
                )
                .addFormDataPart("media_type", mediaType)
                .apply {
                    caption?.let { addFormDataPart("caption", it) }
                    mediaLocation?.let {
                        addFormDataPart("latitude", it.latitude.toString())
                        addFormDataPart("longitude", it.longitude.toString())
                    }
                    if (mediaType == "video" && mediaLocation == null && recordedAt != null) {
                        addFormDataPart("video_recorded_at", Instant.ofEpochMilli(recordedAt).toString())
                    }
                }
                .build()

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId/media")
                .post(requestBody)
                .build()

            Log.d(TAG, "Uploading media to session: $sessionId, file: ${file.name}, type: $mediaType")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val data = json.optJSONObject("data")

                if (data != null) {
                    val result = MediaUploadResult(
                        mediaUuid = data.optString("media_uuid", ""),
                        thumbnailUrl = data.optString("thumbnail_url")?.takeIf { it.isNotBlank() && it != "null" },
                        fullUrl = data.optString("full_url")?.takeIf { it.isNotBlank() && it != "null" },
                        mediaType = data.optString("media_type", mediaType),
                        fileExtension = data.optString("file_extension", file.extension),
                        latitude = data.optDouble("latitude").takeIf { it.isFinite() && it in -90.0..90.0 },
                        longitude = data.optDouble("longitude").takeIf { it.isFinite() && it in -180.0..180.0 },
                        locationEstimated = data.optString("location_source") == "track"
                    )
                    Log.d(TAG, "Media uploaded successfully: ${result.mediaUuid}")
                    Result.success(result)
                } else {
                    Result.failure(Exception("Invalid response from server"))
                }
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Media upload failed: ${response.code} - $errorBody")
                Result.failure(Exception("Upload failed: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error uploading media", e)
            Result.failure(e)
        }
    }

    /**
     * Get all media for a session from server
     */
    suspend fun getSessionMedia(sessionId: String): Result<List<SessionMediaInfo>> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId/media?include_resets=true")
                .get()
                .build()

            Log.d(TAG, "Getting media for session: $sessionId")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val json = JSONObject(response.body?.string() ?: "{}")
                val data = json.optJSONObject("data")
                val mediaArray = data?.optJSONArray("media") ?: JSONArray()

                val mediaList = mutableListOf<SessionMediaInfo>()
                for (i in 0 until mediaArray.length()) {
                    val mediaJson = mediaArray.getJSONObject(i)
                    mediaList.add(
                        SessionMediaInfo(
                            mediaId = mediaJson.optInt("media_id", 0),
                            mediaUuid = mediaJson.optString("media_uuid", ""),
                            mediaType = mediaJson.optString("media_type", ""),
                            fileExtension = mediaJson.optString("file_extension", ""),
                            thumbnailUrl = mediaJson.optString("thumbnail_url")?.takeIf { it.isNotBlank() && it != "null" },
                            fullUrl = mediaJson.optString("full_url")?.takeIf { it.isNotBlank() && it != "null" },
                            caption = mediaJson.optString("caption")?.takeIf { it.isNotBlank() && it != "null" },
                            sortOrder = mediaJson.optInt("sort_order", 0),
                            fileSizeBytes = mediaJson.optLong("file_size_bytes", 0),
                            createdAt = mediaJson.optString("created_at")?.takeIf { it.isNotBlank() && it != "null" },
                            latitude = mediaJson.optDouble("latitude").takeIf { it.isFinite() && it in -90.0..90.0 },
                            longitude = mediaJson.optDouble("longitude").takeIf { it.isFinite() && it in -180.0..180.0 },
                            locationEstimated = mediaJson.optString("location_source") == "track"
                        )
                    )
                }

                Log.d(TAG, "Retrieved ${mediaList.size} media items for session $sessionId")
                Result.success(mediaList)
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Get session media failed: ${response.code} - $errorBody")
                Result.failure(Exception("Failed to get media: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting session media", e)
            Result.failure(e)
        }
    }

    /**
     * Download thumbnail to local cache directory
     */
    suspend fun downloadThumbnail(thumbnailUrl: String, cacheDir: File): Result<File> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            // Construct full URL if relative
            val fullUrl = if (thumbnailUrl.startsWith("http")) {
                thumbnailUrl
            } else {
                "https://${context.getSharedPreferences("UserSettings", Context.MODE_PRIVATE)
                    .getString("websocketserver", "")}$thumbnailUrl"
            }

            val request = Request.Builder()
                .url(fullUrl)
                .get()
                .build()

            Log.d(TAG, "Downloading thumbnail: $fullUrl")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                val body = response.body
                    ?: return@withContext Result.failure(Exception("Empty response body"))

                // Extract UUID from URL for filename
                val uuid = thumbnailUrl.substringAfterLast("/media/").substringBefore("/")
                val thumbnailFile = File(cacheDir, "${uuid}_thumb.jpg")

                FileOutputStream(thumbnailFile).use { output ->
                    body.byteStream().use { input ->
                        input.copyTo(output)
                    }
                }

                Log.d(TAG, "Thumbnail downloaded to: ${thumbnailFile.absolutePath}")
                Result.success(thumbnailFile)
            } else {
                Log.e(TAG, "Thumbnail download failed: ${response.code}")
                Result.failure(Exception("Download failed: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading thumbnail", e)
            Result.failure(e)
        }
    }

    /** Repair an existing upload using the GPS tag in its original local video. */
    suspend fun restoreVideoGps(mediaUuid: String, gps: MediaLocation) = withContext(Dispatchers.IO) {
        val baseUrl = getApiBaseUrl() ?: return@withContext
        val body = JSONObject().put("latitude", gps.latitude).put("longitude", gps.longitude)
        val request = Request.Builder()
            .url("$baseUrl/media/$mediaUuid")
            .put(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) Log.w(TAG, "Video GPS sync failed: ${response.code}")
            }
        } catch (error: IOException) {
            // The local marker is still usable. The next sync can retry with the same UUID.
            Log.w(TAG, "Video GPS sync failed", error)
        }
    }

    /**
     * Delete media from server
     */
    suspend fun deleteMedia(mediaUuid: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/media/$mediaUuid")
                .delete()
                .build()

            Log.d(TAG, "Deleting media: $mediaUuid")

            val response = okHttpClient.newCall(request).execute()

            if (response.isSuccessful) {
                Log.d(TAG, "Media deleted successfully: $mediaUuid")
                Result.success(Unit)
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Media delete failed: ${response.code} - $errorBody")
                Result.failure(Exception("Delete failed: ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting media", e)
            Result.failure(e)
        }
    }

    /**
     * List all sessions from the remote server.
     * Fetches all pages to get complete session list.
     * If filterByUser is true, filters by configured firstname.
     */
    suspend fun listUserSessions(
        firstname: String? = null,
        lastname: String? = null,
        birthdate: String? = null,
        filterByUser: Boolean = false
    ): Result<List<RemoteSessionSummary>> = withContext(Dispatchers.IO) {
        Log.d(TAG, "listUserSessions() called, filterByUser=$filterByUser")
        try {
            val baseUrl = getApiBaseUrl()
            if (baseUrl == null) {
                Log.e(TAG, "Server URL not configured!")
                return@withContext Result.failure(Exception("Server URL not configured"))
            }
            if (filterByUser && firstname.isNullOrBlank()) {
                Log.e(TAG, "User firstname not configured!")
                return@withContext Result.failure(Exception("User firstname not configured"))
            }
            Log.d(TAG, "Using base URL: $baseUrl")

            val allSessions = mutableListOf<RemoteSessionSummary>()
            var page = 1
            var hasMore = true
            val perPage = 100

            while (hasMore) {
                val urlBuilder = "$baseUrl/sessions".toHttpUrl().newBuilder()
                    .addQueryParameter("per_page", perPage.toString())
                    .addQueryParameter("page", page.toString())
                    .addQueryParameter("hide_resets", "true")

                // Only filter by user if explicitly requested
                if (filterByUser && !firstname.isNullOrBlank()) {
                    urlBuilder.addQueryParameter("firstname", firstname)
                    lastname?.takeIf { it.isNotBlank() }?.let {
                        urlBuilder.addQueryParameter("lastname", it)
                    }
                    birthdate?.takeIf { it.isNotBlank() }?.let {
                        urlBuilder.addQueryParameter("birthdate", it)
                    }
                }

                val request = Request.Builder()
                    .url(urlBuilder.build())
                    .get()
                    .build()

                Log.d(TAG, "Listing sessions (page $page, filterByUser=$filterByUser)")

                val response = okHttpClient.newCall(request).execute()

                if (response.isSuccessful) {
                    val json = JSONObject(response.body?.string() ?: "{}")
                    val data = json.optJSONObject("data")
                    val sessionsArray = data?.optJSONArray("sessions") ?: JSONArray()
                    // Total is in the pagination object
                    val pagination = data?.optJSONObject("pagination")
                    val total = pagination?.optInt("total", 0) ?: 0
                    val hasNext = pagination?.optBoolean("has_next", false) ?: false

                    Log.d(TAG, "Page $page: got ${sessionsArray.length()} sessions, total=$total, hasNext=$hasNext, accumulated=${allSessions.size}")

                    for (i in 0 until sessionsArray.length()) {
                        val sessionJson = sessionsArray.getJSONObject(i)
                        allSessions.add(
                            RemoteSessionSummary(
                                sessionId = sessionJson.optString("session_id", ""),
                                eventName = sessionJson.optString("event_name")?.takeIf { it.isNotBlank() && it != "null" },
                                sportType = sessionJson.optString("sport_type")?.takeIf { it.isNotBlank() && it != "null" },
                                startDateTime = sessionJson.optString("start_date_time")?.takeIf { it.isNotBlank() && it != "null" },
                                gpsPointCount = sessionJson.optInt("gps_point_count", 0),
                                startCity = sessionJson.optString("start_city")?.takeIf { it.isNotBlank() && it != "null" },
                                startCountry = sessionJson.optString("start_country")?.takeIf { it.isNotBlank() && it != "null" },
                                isRecording = sessionJson.optBoolean("is_recording", false),
                                firstname = sessionJson.optString("firstname")?.takeIf { it.isNotBlank() && it != "null" },
                                lastname = sessionJson.optString("lastname")?.takeIf { it.isNotBlank() && it != "null" }
                            )
                        )
                    }

                    // Check if there are more pages - use server's has_next flag
                    hasMore = hasNext && sessionsArray.length() > 0
                    page++

                    Log.d(TAG, "After page $page: hasMore=$hasMore (hasNext=$hasNext, arrayLength=${sessionsArray.length()})")

                    // Safety limit to prevent infinite loops
                    if (page > 100) {
                        Log.w(TAG, "Reached page limit (100), stopping pagination")
                        hasMore = false
                    }
                } else {
                    val errorBody = response.body?.string() ?: "Unknown error"
                    Log.e(TAG, "List sessions failed: ${response.code} - $errorBody")
                    return@withContext Result.failure(Exception("API error: ${response.code}"))
                }
            }

            Log.d(TAG, "Found ${allSessions.size} total sessions")
            Result.success(allSessions)
        } catch (e: Exception) {
            Log.e(TAG, "Error listing sessions", e)
            Result.failure(e)
        }
    }

    /**
     * Download full session details including GPS points and lap times
     */
    suspend fun downloadSessionWithDetails(sessionId: String): Result<FullSessionData> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = getApiBaseUrl()
                ?: return@withContext Result.failure(Exception("Server URL not configured"))

            val request = Request.Builder()
                .url("$baseUrl/sessions/$sessionId?include_details=true")
                .get()
                .build()

            Log.d(TAG, "Downloading session details: $sessionId")

            val body = downloadDetailsBody(request)
            currentCoroutineContext().ensureActive()
            run {
                val json = JSONObject(body)
                val data = json.optJSONObject("data")
                    ?: return@withContext Result.failure(Exception("No data in response"))

                // Parse GPS points
                val gpsPointsArray = data.optJSONArray("gps_points") ?: JSONArray()
                val gpsPoints = mutableListOf<GpsPointData>()
                for (i in 0 until gpsPointsArray.length()) {
                    currentCoroutineContext().ensureActive()
                    val point = gpsPointsArray.getJSONObject(i)
                    gpsPoints.add(
                        GpsPointData(
                            latitude = point.optDouble("latitude", 0.0),
                            longitude = point.optDouble("longitude", 0.0),
                            altitude = point.optDouble("altitude").takeIf { !it.isNaN() },
                            receivedAt = point.optString("received_at")?.takeIf { it.isNotBlank() && it != "null" },
                            currentSpeed = point.optDouble("current_speed").takeIf { !it.isNaN() }?.toFloat(),
                            distance = point.optDouble("distance").takeIf { !it.isNaN() },
                            heartRate = point.optInt("heart_rate", 0).takeIf { it > 0 },
                            lap = point.optInt("lap", 1),
                            pressure = point.optDouble("pressure").takeIf { !it.isNaN() && it > 0.0 }?.toFloat(),
                            pressureAccuracy = point.optInt("pressure_accuracy", 0).takeIf { it > 0 },
                            altitudeFromPressure = point.optDouble("altitude_from_pressure").takeIf { !it.isNaN() }?.toFloat(),
                            seaLevelPressure = point.optDouble("sea_level_pressure").takeIf { !it.isNaN() }?.toFloat(),
                            slope = point.optDouble("slope").takeIf { !it.isNaN() },
                            temperature = point.optDouble("temperature").takeIf { !it.isNaN() }?.toFloat(),
                            cumulativeElevationGain = point.optDouble("cumulative_elevation_gain").takeIf { !it.isNaN() }?.toFloat(),
                            // GPS Signal Quality fields
                            horizontalAccuracy = point.optDouble("horizontal_accuracy").takeIf { !it.isNaN() }?.toFloat(),
                            verticalAccuracyMeters = point.optDouble("vertical_accuracy_meters").takeIf { !it.isNaN() }?.toFloat(),
                            numberOfSatellites = point.optInt("number_of_satellites", 0).takeIf { it > 0 },
                            usedNumberOfSatellites = point.optInt("used_number_of_satellites", 0).takeIf { it > 0 },
                            speedAccuracyMetersPerSecond = point.optDouble("speed_accuracy_meters_per_second").takeIf { !it.isNaN() }?.toFloat(),
                            // Weather Condition fields
                            windSpeed = point.optDouble("wind_speed").takeIf { !it.isNaN() }?.toFloat(),
                            windDirection = point.optInt("wind_direction", 0).takeIf { it > 0 },
                            humidity = point.optInt("humidity", 0).takeIf { it > 0 },
                            weatherCode = point.optInt("weather_code", -1).takeIf { it >= 0 }
                        )
                    )
                }

                // Parse lap times
                val lapTimesArray = data.optJSONArray("lap_times") ?: JSONArray()
                val lapTimes = mutableListOf<LapTimeData>()
                for (i in 0 until lapTimesArray.length()) {
                    val lap = lapTimesArray.getJSONObject(i)
                    lapTimes.add(
                        LapTimeData(
                            lapNumber = lap.optInt("lap_number", 0),
                            startTime = lap.optLong("start_time", 0),
                            endTime = lap.optLong("end_time", 0),
                            distance = lap.optDouble("distance", 0.0)
                        )
                    )
                }

                val fullSession = FullSessionData(
                    sessionId = data.optString("session_id", sessionId),
                    eventName = data.optString("event_name")?.takeIf { it.isNotBlank() && it != "null" },
                    sportType = data.optString("sport_type")?.takeIf { it.isNotBlank() && it != "null" },
                    sportFamily = data.optString("sport_family")?.takeIf { it.isNotBlank() && it != "null" },
                    discipline = data.optString("discipline")?.takeIf { it.isNotBlank() && it != "null" },
                    eventFormat = data.optString("event_format")?.takeIf { it.isNotBlank() && it != "null" },
                    comment = data.optString("comment")?.takeIf { it.isNotBlank() && it != "null" },
                    startDateTime = data.optString("start_date_time")?.takeIf { it.isNotBlank() && it != "null" },
                    startCity = data.optString("start_city")?.takeIf { it.isNotBlank() && it != "null" },
                    startCountry = data.optString("start_country")?.takeIf { it.isNotBlank() && it != "null" },
                    startAddress = data.optString("start_address")?.takeIf { it.isNotBlank() && it != "null" },
                    endCity = data.optString("end_city")?.takeIf { it.isNotBlank() && it != "null" },
                    endCountry = data.optString("end_country")?.takeIf { it.isNotBlank() && it != "null" },
                    endAddress = data.optString("end_address")?.takeIf { it.isNotBlank() && it != "null" },
                    gpsPoints = gpsPoints,
                    lapTimes = lapTimes
                )

                Log.d(TAG, "Downloaded session $sessionId with ${gpsPoints.size} GPS points and ${lapTimes.size} lap times")
                Result.success(fullSession)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading session", e)
            Result.failure(e)
        }
    }

    /** Cancellation closes the socket even while a large response body is being read. */
    private suspend fun downloadDetailsBody(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = okHttpClient.newCall(request)
        call.timeout().timeout(3, TimeUnit.MINUTES)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw Exception("API error: ${it.code}")
                        it.body?.string() ?: throw IOException("Empty response body")
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }
}

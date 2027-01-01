package at.co.netconsulting.geotracker.tools

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import at.co.netconsulting.geotracker.domain.Location
import java.io.File
import java.io.InputStream
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Missing or invalid metadata never becomes a marker at a guessed location. */
data class MediaLocation(val latitude: Double, val longitude: Double) {
    companion object {
        fun from(latitude: Double?, longitude: Double?): MediaLocation? =
            if (latitude != null && longitude != null && latitude.isFinite() && longitude.isFinite() &&
                latitude in -90.0..90.0 && longitude in -180.0..180.0
            ) MediaLocation(latitude, longitude) else null

        fun parseVideoLocation(value: String?): MediaLocation? {
            val match = Regex("^([+-]\\d{1,2}(?:\\.\\d+)?)([+-]\\d{1,3}(?:\\.\\d+)?)(?:[+-]\\d+(?:\\.\\d+)?)?/?$")
                .matchEntire(value?.trim() ?: return null) ?: return null
            return from(match.groupValues[1].toDoubleOrNull(), match.groupValues[2].toDoubleOrNull())
        }
    }
}

data class MediaMetadata(val location: MediaLocation? = null, val videoRecordedAtMillis: Long? = null)

// Pair positions by insertion order just as event upload does, before dropping missing GPS fixes.
// As on the server, require an exact match or a fix within 30 seconds on each side.
internal fun videoRouteLocation(times: List<Long>, positions: List<Location>, recordedAt: Long): MediaLocation? {
    if (times.size != positions.size || recordedAt <= 0) return null
    var before: Int? = null
    var after: Int? = null
    for (i in times.indices) {
        val time = times[i]
        if (time <= 0 || time - recordedAt !in -30_000L..30_000L) continue
        val point = positions[i]
        val fix = MediaLocation.from(point.latitude, point.longitude) ?: continue
        if (time == recordedAt) return fix
        if (time < recordedAt && (before == null || time > times[before])) before = i
        if (time > recordedAt && (after == null || time < times[after])) after = i
    }
    if (before == null || after == null) return null
    val nearest = if (recordedAt - times[before] <= times[after] - recordedAt) before else after
    return MediaLocation(positions[nearest].latitude, positions[nearest].longitude)
}

object MediaLocationExtractor {
    private val pixelName = Regex("""PXL_(\d{8}_\d{9})\.mp4""", RegexOption.IGNORE_CASE)
    private val pixelFormat = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmssSSS")
        .withResolverStyle(ResolverStyle.STRICT)
    private val compactDate = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss[.SSS]X")
        .withResolverStyle(ResolverStyle.STRICT)

    // Pixel camera filenames encode the start in UTC. A shared copy's container may
    // have been created later. Never substitute the upload or file modification time.
    internal fun videoTime(displayName: String?, dateTaken: Long?, fileDate: String?): Long? {
        val stamp = pixelName.matchEntire(displayName.orEmpty())?.groupValues?.get(1)
        if (stamp != null) {
            try {
                return LocalDateTime.parse(stamp, pixelFormat).toInstant(ZoneOffset.UTC).toEpochMilli()
            } catch (_: DateTimeException) { }
        }
        dateTaken?.takeIf { it > 0 }?.let { return it }
        if (fileDate == null) return null
        return try {
            val date = if (fileDate.getOrNull(4) == '-') DateTimeFormatter.ISO_OFFSET_DATE_TIME else compactDate
            Instant.from(date.parse(fileDate)).toEpochMilli().takeIf { it > 0 }
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    // Document providers need not support requesting the original. Fall back to the selected file.
    fun openOriginal(context: Context, uri: Uri): InputStream? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val mediaUri = if (uri.authority == MediaStore.AUTHORITY) uri else MediaStore.getMediaUri(context, uri) ?: uri
                context.contentResolver.openInputStream(MediaStore.setRequireOriginal(mediaUri))?.let { return it }
            } catch (_: Exception) { }
        }
        return context.contentResolver.openInputStream(uri)
    }

    fun extract(file: File, mediaType: String, displayName: String? = null, dateTaken: Long? = null): MediaMetadata {
        if (mediaType != "video") {
            return try {
                val coordinates = ExifInterface(file).latLong
                MediaMetadata(MediaLocation.from(coordinates?.get(0), coordinates?.get(1)))
            } catch (_: Exception) {
                MediaMetadata()
            }
        }
        var location: MediaLocation? = null
        var fileDate: String? = null
        try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                location = MediaLocation.parseVideoLocation(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION))
                fileDate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            } finally {
                retriever.release()
            }
        } catch (_: Exception) {
            // Some document providers supply a capture time even for unsupported video containers.
        }
        return MediaMetadata(location ?: mp4Location(file), videoTime(displayName, dateTaken, fileDate))
    }
}

package at.co.netconsulting.geotracker.tools

import at.co.netconsulting.geotracker.domain.Location
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant

class MediaLocationTest {
    @Test fun `reads Pixel GPS after a large size mdat and ignores video payload and malformed boxes`() {
        fun box(type: String, body: ByteArray) = ByteBuffer.allocate(body.size + 8)
            .putInt(body.size + 8).put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()
        val text = "+48.2082+16.3738/".toByteArray()
        val tag = box("©xyz", byteArrayOf(0, text.size.toByte(), 0x15, 0xc7.toByte()) + text)
        val mdat = ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray())
            .putLong(16L + tag.size).array() + tag
        val movie = box("moov", box("udta", tag))
        val file = File.createTempFile("pixel", ".mp4")
        try {
            file.writeBytes(mdat + movie)
            assertEquals(MediaLocation(48.2082, 16.3738), mp4Location(file))
            file.writeBytes(mdat)
            assertNull(mp4Location(file))
            file.writeBytes(movie.copyOf(movie.size - 1))
            assertNull(mp4Location(file))
            file.writeBytes(movie.also { it[3] = 4 })
            assertNull(mp4Location(file))
        } finally {
            file.delete()
        }
    }

    @Test fun `reads ISO 6709 video locations including altitude and southern hemisphere`() {
        assertEquals(MediaLocation(48.2082, 16.3738), MediaLocation.parseVideoLocation("+48.2082+016.3738/"))
        assertEquals(MediaLocation(48.2082, 16.3738), MediaLocation.parseVideoLocation("+48.2082+16.3738/"))
        assertEquals(MediaLocation(-33.86, -151.2), MediaLocation.parseVideoLocation("-33.86-151.20+15.5/"))
        assertEquals(MediaLocation(0.0, 0.0), MediaLocation.parseVideoLocation("+00.0+000.0/"))
    }

    @Test fun `Pixel start time survives a Google Photos copy without GPS or with a later container date`() {
        val expected = Instant.parse("2026-08-01T10:00:08.117Z").toEpochMilli()
        val name = "PXL_20260801_100008117.mp4"
        assertEquals(expected, MediaLocationExtractor.videoTime(name, null, null))
        assertEquals(expected, MediaLocationExtractor.videoTime(name, expected + 5000, "20260801T100013.000Z"))
        assertEquals(expected, MediaLocationExtractor.videoTime("clip.mp4", expected, null))
        assertEquals(expected, MediaLocationExtractor.videoTime(null, null, "20260801T100008.117Z"))
        assertEquals(expected, MediaLocationExtractor.videoTime(null, null, "2026-08-01T12:00:08.117+02:00"))
        assertNull(MediaLocationExtractor.videoTime("PXL_20260230_100008117.mp4", 0L, "20260801T100008"))
        assertNull(MediaLocationExtractor.videoTime("VID_20260801_100008117.mp4", null, null))
    }

    @Test fun `estimates only from nearby fixes in the paired event track`() {
        val times = listOf(100_000L, 105_000L, 110_000L)
        val positions = listOf(48.0, -999.0, 48.1).map { Location(eventId = 1, latitude = it, longitude = 16.0, altitude = 0.0) }
        assertEquals(MediaLocation(48.0, 16.0), videoRouteLocation(times, positions, 100_000))
        assertEquals(MediaLocation(48.0, 16.0), videoRouteLocation(times, positions, 105_000))
        assertEquals(MediaLocation(48.1, 16.0), videoRouteLocation(times, positions, 108_000))
        assertNull(videoRouteLocation(times, positions, 99_999))
        assertNull(videoRouteLocation(times, positions, 110_001))
        assertNull(videoRouteLocation(times.take(2), positions, 100_000))
        assertNull(videoRouteLocation(listOf(1L, 105_000L, 110_000L), positions, 105_000))
    }

    @Test fun `ignores absent malformed and out of range coordinates`() {
        listOf(null, "", "48,16", "+91.0+016.0/", "+48.0+181.0/", "+48.0", "+48.0+016.0/junk")
            .forEach { assertNull(it, MediaLocation.parseVideoLocation(it)) }
        assertNull(MediaLocation.from(Double.NaN, 16.0))
        assertNull(MediaLocation.from(48.0, Double.POSITIVE_INFINITY))
        assertNull(MediaLocation.from(null, 16.0))
        assertNull(MediaLocation.from(48.0, null))
        assertEquals(MediaLocation(-90.0, 180.0), MediaLocation.from(-90.0, 180.0))
    }
}

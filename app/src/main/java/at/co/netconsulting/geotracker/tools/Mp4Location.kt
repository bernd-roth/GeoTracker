package at.co.netconsulting.geotracker.tools

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

// Some Android retrievers omit the QuickTime location tag. Walk only the named
// boxes, seeking past the video payload even when the movie header is at EOF.
internal fun mp4Location(file: File): MediaLocation? = try {
    RandomAccessFile(file, "r").use { input ->
        var end = input.length()
        for (box in listOf("moov", "udta", "©xyz")) {
            end = input.findBox(box, end) ?: return null
        }
        if (end - input.filePointer < 4) return null
        val size = input.readUnsignedShort()
        input.readUnsignedShort() // language
        if (size !in 1..128 || size > end - input.filePointer) return null
        val bytes = ByteArray(size)
        input.readFully(bytes)
        MediaLocation.parseVideoLocation(bytes.toString(Charsets.US_ASCII))
    }
} catch (_: IOException) {
    null
}

private fun RandomAccessFile.findBox(name: String, end: Long): Long? {
    val type = ByteArray(4)
    // Bound the work on corrupt files containing many tiny boxes.
    repeat(4096) {
        if (end - filePointer < 8) return null
        val start = filePointer
        val length = readInt().toLong() and 0xffffffffL
        readFully(type)
        val size = when (length) {
            0L -> end - start
            1L -> if (end - filePointer >= 8) readLong() else return null
            else -> length
        }
        if (size < filePointer - start || size > end - start) return null
        if (type.toString(Charsets.ISO_8859_1) == name) return start + size
        seek(start + size)
    }
    return null
}

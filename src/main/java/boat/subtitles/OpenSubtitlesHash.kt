package boat.subtitles

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The hash OpenSubtitles knows a video by ("moviehash"): its size plus the sum of the first and the last 64 KiB read as
 * 64-bit little-endian numbers, as 16 hex digits. A subtitle uploaded with the hash of a video was timed on that very
 * file. Only 128 KiB of the file are read, which is quick on the rclone mount as well.
 */
object OpenSubtitlesHash {
    private const val CHUNK = 64 * 1024

    /** The hash of [file], null for a file smaller than 128 KiB (no video), which OpenSubtitles doesn't hash. */
    fun of(file: File): String? = RandomAccessFile(file, "r").use { input ->
        val size = input.length()
        if (size < 2L * CHUNK) return null
        fun sum(position: Long): Long {
            val chunk = ByteArray(CHUNK)
            input.seek(position)
            input.readFully(chunk)
            val longs = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
            var total = 0L
            while (longs.hasRemaining()) total += longs.get()
            return total
        }
        // the sum overflows on purpose, it is taken modulo 2^64
        String.format(java.util.Locale.ROOT, "%016x", size + sum(0) + sum(size - CHUNK))
    }
}

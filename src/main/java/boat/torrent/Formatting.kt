package boat.torrent

import java.io.UnsupportedEncodingException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.CharacterIterator
import java.text.StringCharacterIterator
import java.time.Duration

/** Sizes, durations and url encoding as boat shows and sends them. */
object Formatting {
    fun urlEncode(string: String): String {
        return try {
            URLEncoder.encode(string, StandardCharsets.UTF_8.toString())
        } catch (e: UnsupportedEncodingException) {
            string
        }
    }

    fun urlDecode(string: String): String {
        return try {
            URLDecoder.decode(string, StandardCharsets.UTF_8.toString())
        } catch (e: UnsupportedEncodingException) {
            string
        }
    }

    /**
     * Percent-encodes bytes (e.g. an info hash) for a query string. Everything except letters, digits and `-_.~` is
     * encoded as %XX. Not URLCodec, it turns a space byte into "+", which trackers don't decode, so about 7% of the
     * info hashes (the ones containing the byte 0x20) were asked for under a wrong hash.
     */
    fun urlEncode(bytes: ByteArray?): String {
        val encoded = StringBuilder()
        bytes?.forEach { byte ->
            val char = (byte.toInt() and 0xff).toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-_.~") {
                encoded.append(char)
            } else {
                encoded.append('%').append("%02X".format(byte.toInt() and 0xff))
            }
        }
        return encoded.toString()
    }

    fun humanReadableByteCountBinary(bytes: Long): String {
        val absB = if (bytes == Long.MIN_VALUE) Long.MAX_VALUE else Math.abs(bytes)
        if (absB < 1024) {
            return "$bytes B"
        }
        var value = absB
        val ci: CharacterIterator = StringCharacterIterator("KMGTPE")
        var i = 40
        while (i >= 0 && absB > 0xfffccccccccccccL shr i) {
            value = value shr 10
            ci.next()
            i -= 10
        }
        value *= java.lang.Long.signum(bytes).toLong()
        return String.format("%.2f %ciB", value / 1024.0, ci.current())
    }

    fun formatDuration(duration: Duration): String {
        return if (duration.toDays() > 0) {
            String.format(
                "D: %sdays %shrs %smin %ssec",
                duration.toDays(),
                duration.toHours() % 24,
                duration.toMinutes() % 60,
                duration.seconds % 60
            )
        } else {
            String.format(
                "D: %shrs %smin %ssec",
                duration.toHours() % 24,
                duration.toMinutes() % 60,
                duration.seconds % 60
            )
        }
    }

    private val commaRegex = ",".toRegex()

    fun cleanNumberString(value: String): String {
        return value.replace(commaRegex, "")
    }
}

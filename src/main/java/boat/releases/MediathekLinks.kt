package boat.releases

import java.net.URI

/**
 * The video files of the German public broadcasters (ARD, ZDF, the regional ones, 3sat, KiKA, ...). Only plain files at
 * their own servers: a stream (m3u8, which is all ORF, SRF and most of ARTE have) can't be copied as a file.
 */
object MediathekLinks {
    private val HOST = Regex(
        "(?:[a-z0-9-]+\\.)*(?:ard-mcdn|daserste|br|zdf)\\.de|" +
            "(?:n?rodlzdf|tvdlzdf|downloadzdf|wdrmedien|srstorage01|arteptweb)-a\\.akamaihd\\.net|funk-02dd\\.akamaized\\.net"
    )
    private val SUBTITLE_HOST = Regex("utstreaming\\.zdf\\.de|api\\.ardmediathek\\.de|www\\.kika\\.de")
    private val RESOLUTION = Regex("(?<![0-9])[0-9]{3,4}x([0-9]{3,4})(?![0-9])")
    private val ZDF_PROFILE = Regex("_p(3[5-7])v[0-9]+\\.mp4$")

    /** Whether [uri] is a video file of a public broadcaster, https and at one of their servers. */
    fun isVideoFile(uri: String): Boolean = isAt(uri, HOST) && uri.substringBefore('?').endsWith(".mp4", ignoreCase = true)

    /** Whether [uri] are subtitles of a public broadcaster in the format boat converts (EBU-TT-D). */
    fun isSubtitle(uri: String): Boolean = isAt(uri, SUBTITLE_HOST)

    private fun isAt(uri: String, hosts: Regex): Boolean {
        val parsed = runCatching { URI(uri) }.getOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) && parsed.userInfo == null && parsed.port in setOf(-1, 443) &&
            parsed.host?.lowercase()?.matches(hosts) == true
    }

    /** The height of the picture as far as the name of the file tells it, else null: some old programmes are only SD. */
    fun heightOf(uri: String): Int? =
        RESOLUTION.find(uri)?.groupValues?.get(1)?.toInt()
            ?: ZDF_PROFILE.find(uri)?.groupValues?.get(1)?.let { if (it == "37") 1080 else 720 }
}

package boat.releases

import java.util.Locale

/** What a magnet uri tells about its torrent. */
object MagnetUris {
    private val infoHashPattern = Regex("btih:([a-zA-Z0-9]+)")
    private val namePattern = Regex("[?&]dn=([^&]*)", RegexOption.IGNORE_CASE)

    /** The btih hash, lowercase, null for other uris (e.g. direct download urls). */
    fun infoHash(uri: String): String? = infoHashPattern.find(uri)?.groupValues?.get(1)?.lowercase(Locale.ROOT)

    /** The display name (`dn`), still url encoded, null if there is none. */
    fun displayName(uri: String): String? = namePattern.find(uri)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
}

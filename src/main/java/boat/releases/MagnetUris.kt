package boat.releases

import java.util.Locale

/** What a magnet uri tells about its torrent. */
object MagnetUris {
    private val infoHashPattern = Regex("btih:([a-zA-Z0-9]+)")
    private val namePattern = Regex("[?&]dn=([^&]*)", RegexOption.IGNORE_CASE)
    private val base32HashPattern = Regex("[A-Za-z2-7]{32}")
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /**
     * The btih hash as lowercase hex, null for other uris (e.g. direct download urls). A hash in base32 (32 characters,
     * some engines and clients write it so) is the same torrent as its hex form, it is given as hex too.
     */
    fun infoHash(uri: String): String? {
        val hash = infoHashPattern.find(uri)?.groupValues?.get(1) ?: return null
        return (if (base32HashPattern.matches(hash)) base32ToHex(hash) else hash).lowercase(Locale.ROOT)
    }

    /** The display name (`dn`), still url encoded, null if there is none. */
    fun displayName(uri: String): String? = namePattern.find(uri)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    // 32 characters of 5 bits are the 20 bytes of the hash
    private fun base32ToHex(hash: String): String {
        val bits = StringBuilder()
        hash.uppercase(Locale.ROOT).forEach { bits.append(Integer.toBinaryString(BASE32_ALPHABET.indexOf(it)).padStart(5, '0')) }
        return bits.chunked(4).joinToString("") { Integer.toHexString(it.toInt(2)) }
    }
}

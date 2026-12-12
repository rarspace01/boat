package boat.search

import org.apache.logging.log4j.util.Strings
import java.util.*
import java.util.function.Consumer
import boat.core.Formatting
import boat.core.TorrentFile

/** The names of releases: normalized for matching, without release tags, the media type, the name of a magnet and the size. */
object ReleaseNames {
    const val REGEX_RELEASE_GROUP = "(-[A-Za-z\\s]+)"
    private val torrentService = TorrentService(null)

    // the extension must be a word of its own, otherwise names like "Cuvi" or "Shorts" count as media files
    val mediaFileRegex = Regex("(?<![a-z0-9])(mp4|mkv|avi|divx|ts|mpeg|divx|xvid|mov|webm|wmv|avchd|flv)\$")
    val seriesRegex = "(s[0-9]{1,2}[a-z]+)|(season)".toRegex()

    // compiled once, a search rates thousands of names; the tags are text ("5.1" must not match "5x1"). A regex can
    // only match if its tag is in the string, the much cheaper check comes first: most names have only a few tags
    private class ReleaseTag(val text: String, val regex: Regex) {
        val lowerCaseText: String = text.lowercase(Locale.ROOT)
    }

    private val releaseTagCleaners: List<ReleaseTag> by lazy {
        torrentService.getReleaseTags().filter { it.isNotBlank() }.map { ReleaseTag(it, "([ .-]+${Regex.escape(it)})([ .-]+|$)".toRegex()) }
    }
    private val releaseTagRemovers: List<ReleaseTag> by lazy {
        torrentService.getReleaseTags().filter { it.isNotBlank() }.map { ReleaseTag(it, "\\s(?i)${Regex.escape(it)}\\s".toRegex()) }
    }

    private val releaseGroupRegex = REGEX_RELEASE_GROUP.toRegex()
    private val quoteLikeRegex = "['`´!]".toRegex()
    private val commaRegex = ",".toRegex()
    private val doubleQuoteRegex = "\"".toRegex()
    private val bracketTagRegex = "\\[[A-Za-z0-9. -]*\\]".toRegex()
    private val lowerCaseBracketTagRegex = "\\[[a-z0-9. -]*\\]".toRegex()
    private val parenthesesRegex = "[()]+".toRegex()
    private val whitespaceRegex = "\\s".toRegex()
    private val dotRegex = "\\.".toRegex()

    fun extractTorrentSizeFromString(tempTorrent: SearchHit): Double {
        return extractTorrentSizeFromString(tempTorrent.size)
    }

    /**
     * The size in MB of strings like "1.5 GiB" or "700 MB", 0 if the unit or number isn't understood.
     */
    fun extractTorrentSizeFromString(sizeString: String): Double {
        val megabytesPerUnit = when {
            sizeString.contains("TiB") || sizeString.contains("TB") -> 1024.0 * 1024.0
            sizeString.contains("GiB") || sizeString.contains("GB") -> 1024.0
            sizeString.contains("MiB") || sizeString.contains("MB") -> 1.0
            else -> return 0.0
        }
        val value = sizeString.replace(sizeUnitAndTagPattern, "").trim { it <= ' ' }.toDoubleOrNull() ?: return 0.0
        return (value * megabytesPerUnit).toLong().toDouble()
    }

    private val sizeUnitAndTagPattern = "(TiB)|(TB)|(GiB)|(GB)|(MiB)|(MB)|(<.*?>)".toRegex()

    fun getNormalizedTorrentString(name: String): String {
        val lowerCase = name.replace(releaseGroupRegex, "").lowercase(Locale.getDefault())
        val trimmedAndCleaned =
            lowerCase.trim { it <= ' ' }.replace(quoteLikeRegex, "").replace(commaRegex, ".")
                .replace(bracketTagRegex, "")
        val regexCleaned = getRegexCleaned(trimmedAndCleaned)
        return regexCleaned.replace(parenthesesRegex, "").replace(whitespaceRegex, "").replace(dotRegex, "")
    }

    private fun getRegexCleaned(inputString: String): String =
        releaseTagCleaners.fold(inputString) { cleaned, tag -> if (cleaned.contains(tag.text)) cleaned.replace(tag.regex, ".") else cleaned }

    fun getNormalizedTorrentStringWithSpaces(name: String): String {
        val lowerCase =
            name.replace(releaseGroupRegex, "").lowercase(Locale.getDefault()).replace(doubleQuoteRegex, "")
        return getRegexCleaned(
            lowerCase.trim { it <= ' ' }.replace(quoteLikeRegex, "").replace(lowerCaseBracketTagRegex, "")
                .replace(commaRegex, ".")
        ).replace(parenthesesRegex, "").replace(dotRegex, " ").trim { it <= ' ' }
    }

    fun getNormalizedTorrentStringWithSpacesKeepCase(name: String?): String? {
        if (name == null) {
            return null
        }
        val string =
            name.replace(releaseGroupRegex, "").lowercase(Locale.getDefault()).replace(doubleQuoteRegex, "")
        return getRegexCleaned(string.trim { it <= ' ' }
            .replace(bracketTagRegex, "")).replace(dotRegex, " ").trim { it <= ' ' }
    }

    fun buildMagnetUriFromHash(hash: String?, torrentName: String): String {
        return "magnet:?xt=urn:btih:$hash&dn=${Formatting.urlEncode(torrentName)}&tr=http://tracker.opentrackr.org:1337/announce"
    }

    fun determineTypeOfMedia(string: String?): TorrentType {
        val cleanedString = string!!.lowercase(Locale.getDefault())

        if (cleanedString.contains(mediaFileRegex)) {
            return if (cleanedString.contains(seriesRegex)) {
                TorrentType.SERIES_SHOWS
            } else //if (isMovieString(cleanedString)){
            {
                TorrentType.MOVIES
            }
        }
        return TorrentType.TRANSFER
    }

    fun prepareTorrentName(torrentName: String?): String {
        val normalizedTorrentStringWithSpaces = getNormalizedTorrentStringWithSpacesKeepCase(torrentName)
        return removeReleaseTags(normalizedTorrentStringWithSpaces)
    }

    private fun removeReleaseTags(string: String?): String {
        var removed = string.orEmpty()
        // the tags ignore the case (ASCII only, the tags are ASCII), the lower case string is only made again when a tag was removed
        var lowerCase = removed.lowercase(Locale.ROOT)
        for (tag in releaseTagRemovers) {
            if (!lowerCase.contains(tag.lowerCaseText)) continue
            removed = removed.replace(tag.regex, " ")
            lowerCase = removed.lowercase(Locale.ROOT)
        }
        return removed
    }

    fun determineTypeOfMedia(filesFromTorrent: List<TorrentFile>): TorrentType {
        val countMap: MutableMap<TorrentType, Int> = EnumMap(TorrentType::class.java)
        filesFromTorrent.forEach(Consumer { (_, name): TorrentFile -> countMap.compute(determineTypeOfMedia(name)) { _: TorrentType?, integer: Int? -> if (integer == null) 1 else integer + 1 } })
        if (countMap.entries.isEmpty()) return TorrentType.TRANSFER
        val maxEntry: Map.Entry<TorrentType, Int> = countMap.entries.maxBy { it.value }
        return maxEntry.key
    }

    /**
     * Strips special characters (e.g. ":" or "-") from a title for better search results,
     * "Mikizac: Ipamiraruk - Fuvavod" becomes "Mikizac Ipamiraruk Fuvavod"
     */
    fun removeSpecialCharacters(title: String): String {
        return title.replace("['`´’]".toRegex(), "")
            .replace("[^\\p{L}\\p{N}]+".toRegex(), " ")
            .trim()
    }

    fun extractTorrentName(torrent: SearchHit): String {
        return if (isUsableName(torrent.name)) {
            torrent.name
        } else {
            nameFromUri(torrent.magnetUri) ?: hashFromUri(torrent.magnetUri) ?: torrent.magnetUri
        }
    }

    /**
     * Resolves a name that is safe to be used as file/folder name. Multifilehosters sometimes report the (truncated)
     * magnet uri as name, so the first usable candidate wins, falling back to the dn or hash of the magnet uri.
     */
    fun resolveDownloadName(name: String, uri: String, vararg fallbackNames: String?): String {
        val candidates = listOf(name, uri) + fallbackNames
        return listOf(name, *fallbackNames).firstOrNull { isUsableName(it) }
            ?: candidates.firstNotNullOfOrNull { nameFromUri(it) }
            ?: candidates.firstNotNullOfOrNull { hashFromUri(it) }
            ?: name
    }

    fun isMagnetUriLike(name: String?): Boolean {
        if (name == null) return false
        val lowercasedName = name.trim().lowercase(Locale.ROOT)
        return lowercasedName.startsWith("magnet:") || lowercasedName.contains("xt=urn:btih:") || lowercasedName.contains("urn:btih:")
    }

    private fun isUsableName(name: String?): Boolean {
        return Strings.isNotBlank(name) && name != "null" && !isMagnetUriLike(name)
    }

    private fun nameFromUri(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        if (!isMagnetUriLike(uri)) {
            return if (uri.startsWith("http")) Formatting.urlDecode(uri.substringBefore("?").substringAfterLast("/")).ifBlank { null } else null
        }
        val nameFromUri = MagnetUris.displayName(uri)?.let { Formatting.urlDecode(it) }
        return if (isUsableName(nameFromUri)) nameFromUri else null
    }

    private fun hashFromUri(uri: String?): String? {
        if (uri.isNullOrBlank() || !isMagnetUriLike(uri)) return null
        return MagnetUris.infoHash(uri)
    }
}

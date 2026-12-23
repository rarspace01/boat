package boat.media

import java.util.Locale

/** The language codes of TMDB ("ja") and TVDB ("jpn") as two letter codes. */
internal object OriginalLanguage {
    private val twoLetterCodes = Locale.getISOLanguages()
        .mapNotNull { code -> runCatching { Locale.of(code).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { it to code } }.toMap()

    // "cn" is Cantonese at TMDB, whose subtitles are Chinese ones; TVDB has "zhtw" and the like and "pt" as three letters
    private val others = mapOf("cn" to "zh", "zhtw" to "zh", "yue" to "zh", "nb" to "no", "nob" to "no", "nno" to "no", "nn" to "no")

    /** Null for no code, or for a title without speech ("xx", "zxx"). */
    fun code(code: String?): String? {
        val lower = code?.trim()?.lowercase() ?: return null
        return others[lower] ?: lower.takeIf { it.length == 2 && it in Locale.getISOLanguages() } ?: twoLetterCodes[lower]
    }
}

package boat.rename

import boat.releases.MediaExtensions
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Facts about a media file taken from its name and folders: resolution, codec, subtitle language, extras.
 */
object FileAttributes {
    val letterOSeasonPattern = "(?<=^|[^a-zA-Z0-9])[Ss][Oo](?=[0-9][Ee][0-9])".toRegex()

    // any height like 360p, 405p, 1080i or 1440p, also with a frame rate like "hd720p30"
    val resolutionPattern = "(?i)(?<![a-z0-9])(?:hd)?([0-9]{3,4})([pi])(?:[0-9]{2})?(?![a-z0-9])".toRegex()

    val kResolutionPattern = "(?i)(?<![a-z0-9])([248]k)(?![a-z0-9])".toRegex()

    // width and height like 1920x1080 or 1280x960
    val dimensionsPattern = "(?<![0-9])([0-9]{3,4})x([0-9]{3,4})(?![0-9])".toRegex()

    private val resolutionHeights = 240..4320

    val codecPattern = "(?i)(?<=^|[^a-zA-Z0-9])(x265|x264|h265|h264|hevc|avc|xvid|divx|av1|vp9|h\\.264|h\\.265|x\\.264|x\\.265)(?=[^a-zA-Z0-9]|$)".toRegex()

    val movieExtraPattern = "(?i)(?<=^|[^a-zA-Z0-9])(?:sample|trailer|trailers|featurette|featurettes|extra|extras|bonus|behind[\\s_.-]?the[\\s_.-]?scenes|deleted[\\s_.-]scenes?|interviews?)(?=[^a-zA-Z0-9]|$)".toRegex()

    val subtitleExtensions = MediaExtensions.subtitle

    val videoExtensions = MediaExtensions.video

    internal val languageCodes = java.util.Locale.getISOLanguages().flatMap { listOfNotNull(it, runCatching { java.util.Locale.of(it).isO3Language }.getOrNull()) }.toSet() +
            setOf("alb", "arm", "baq", "bur", "chi", "cze", "dut", "fre", "geo", "ger", "gre", "ice", "mac", "mao", "may", "per", "rum", "slo", "tib", "wel")

    // the bibliographic codes ("ger") which the files use as well as the terminology codes ("deu") of Locale
    private val bibliographicCodes = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs", "dut" to "nl",
        "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is", "mac" to "mk", "mao" to "mi",
        "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy",
    )
    private val twoLetterCodes: Map<String, String> = java.util.Locale.getISOLanguages()
        .mapNotNull { code -> runCatching { java.util.Locale.of(code).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { it to code } }
        .toMap() + bibliographicCodes

    /** "en" for "eng", "en" and "EN", null for anything which isn't a language code. */
    fun languageCode(code: String?): String? {
        val lower = code?.lowercase()?.trim() ?: return null
        return when {
            lower.length == 2 && lower in java.util.Locale.getISOLanguages() -> lower
            lower.length == 3 -> twoLetterCodes[lower]
            else -> null
        }
    }

    /**
     * Files worth renaming for a movie, everything else (nfo, txt, images, ...) is left untouched.
     */
    fun isMovieFile(file: File): Boolean {
        val extension = file.extension.lowercase()
        return extension in videoExtensions || extension in subtitleExtensions
    }

    fun extractResolution(file: File): String? {
        var current: File? = file
        var depth = 0
        while (current != null && depth < 4) {
            val name = decodeIfEncoded(current.name)
            resolutionPattern.findAll(name).firstOrNull { it.groupValues[1].toInt() in resolutionHeights }
                ?.let { return it.groupValues[1] + it.groupValues[2].lowercase() }
            kResolutionPattern.find(name)?.let { return it.groupValues[1].lowercase() }
            dimensionsPattern.findAll(name).firstOrNull { it.groupValues[2].toInt() in resolutionHeights && it.groupValues[1].toInt() > it.groupValues[2].toInt() }
                ?.let { return it.groupValues[2] + "p" }
            current = current.parentFile
            depth++
        }
        return null
    }

    fun extractCodec(file: File): String? {
        var current: File? = file
        var depth = 0
        while (current != null && depth < 4) {
            val name = decodeIfEncoded(current.name)
            val match = codecPattern.find(name)
            if (match != null) {
                return match.groupValues[1].lowercase().replace(".", "")
            }
            current = current.parentFile
            depth++
        }
        return null
    }

    private val titleYearPattern = "(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])".toRegex()

    private fun extraWord(match: MatchResult) = match.value.lowercase().filter { it.isLetter() }

    // "Movie (1960) + Extras" is the movie released together with its extras, "Movie+Title+Extras" has plus signs for spaces
    // ("Movie +Extras" has a separator in front of the plus sign)
    private val withExtrasPattern = ("(?i)(?:\\+[\\s._-]+|(?<=[\\s._-])\\+|&[\\s._-]*|(?<![a-z0-9])(?:with|and|incl|including|includes)[\\s._-]+)" +
            "(?:extras?|bonus|samples?|trailers?|featurettes?)(?![a-z0-9])").toRegex()

    // extras which movieExtraPattern doesn't know, they are common words of titles
    private val otherExtraPattern = "(?i)(?<![a-z0-9])(?:making[\\s._-]*of|bloopers?|outtakes?|gag[\\s._-]*reel|deleted|commentary)(?![a-z0-9])".toRegex()

    /** [name] without the extras the movie comes with: "Movie (1960)" of "Movie (1960) + Extras" or "Movie (1960) with Sample". */
    fun withoutIncludedExtras(name: String): String = name.replace(withExtrasPattern, " ")

    /**
     * True for the movie in a folder which has its extras as well, like "Movie (1960) + Extras/Movie.1960.mkv". Only a
     * file with the title of the folder is the movie, any other one next to it ("Making of.mkv") may be an extra.
     */
    fun isMovieInFolderWithExtras(file: File): Boolean {
        val folder = file.parentFile?.let { decodeIfEncoded(it.name) } ?: return false
        val folderTitle = withoutIncludedExtras(folder)
        if (folderTitle == folder || movieExtraPattern.containsMatchIn(folderTitle)) return false
        val name = decodeIfEncoded(file.nameWithoutExtension)
        if (isExtraName(name) || otherExtraPattern.containsMatchIn(name)) return false
        val title = MovieNameParser.normalizeMovieTitle(MovieNameParser.parseMovieName(folderTitle).first)
        return title.isNotEmpty() && title == MovieNameParser.normalizeMovieTitle(MovieNameParser.parseMovieName(withoutIncludedExtras(name)).first)
    }

    /**
     * A leading "Interview" or "Trailer" followed by a year is the title of a movie ("Interview.with.the.Vampire.1994"), no
     * extra, and neither are the extras a movie comes with ("Movie + Extras"). Neither is a word of [titleWords], the
     * extra words in the title of the movie the file was identified as.
     */
    private fun isExtraName(name: String, titleWords: Set<String> = emptySet()): Boolean {
        val ownName = withoutIncludedExtras(name)
        return movieExtraPattern.findAll(ownName).any { match ->
            extraWord(match) !in titleWords &&
                    (match.range.first != 0 || !titleYearPattern.containsMatchIn(ownName.substring(match.range.last + 1)))
        }
    }

    /**
     * True for a trailer, sample, interview or other extra of a movie. With the [movieTitle] the file was identified as,
     * an extra word which is part of the title ("Interview" of "The Bogabo Interview") doesn't make the file an extra.
     */
    fun isMovieExtra(file: File, movieTitle: String? = null): Boolean {
        val titleWords = movieTitle?.let { title -> movieExtraPattern.findAll(title).map(::extraWord).toSet() } ?: emptySet()
        return isExtraName(decodeIfEncoded(file.nameWithoutExtension), titleWords) ||
                file.parentFile?.takeUnless { isMovieInFolderWithExtras(file) }?.let { folder ->
                    movieExtraPattern.findAll(decodeIfEncoded(folder.name)).any { extraWord(it) !in titleWords }
                } == true
    }

    /**
     * The language of a subtitle with its flags, "en" or "en.forced", null if it isn't known. In this order: the code in
     * its name ("Movie.en.srt"), a name or folder which is nothing but a language ("2_English.srt", "Danish/Movie.idx"),
     * the text of [content] (null: it can't be read), and for an episode ([isEpisode]) a language anywhere in the name or
     * folder. A movie may have one in its title.
     */
    fun subtitleLanguage(file: File, isEpisode: Boolean, content: File? = file): String? =
        extractSubtitleLanguage(file)
            ?: languageOfNameOrFolder(file)
            ?: content?.let { SubtitleLanguageDetector.detect(it) }?.let { language -> (listOf(language) + flagsOf(file)).joinToString(".") }
            ?: if (isEpisode) languageWordOf(file) else null

    /** The flags at the end of the name: "forced" of "Movie.forced.srt". */
    internal fun flagsOf(file: File): List<String> =
        file.nameWithoutExtension.lowercase().split('.').drop(1).takeLastWhile { it in languageFlags }

    /**
     * The srt [file] with the language of its text in its name, else as it is ("Movie.sdh.srt" as "Movie.en.sdh.srt").
     * Null if there is a language in the name already or the text doesn't tell it.
     */
    internal fun withLanguageOfText(file: File): File? {
        if (!file.extension.equals("srt", ignoreCase = true) || extractSubtitleLanguage(file) != null) return null
        val language = SubtitleLanguageDetector.detect(file) ?: return null
        val end = flagsOf(file).sumOf { it.length + 1 } + file.extension.length + 1
        return File(file.parentFile, file.name.dropLast(end) + "." + language + file.name.takeLast(end))
    }

    /** A name like the one of a video next to it, or a folder with videos, is a title ("Dutch.srt" of "Dutch.mkv"). */
    private fun languageOfNameOrFolder(file: File): String? {
        val videos by lazy { file.parentFile?.listFiles().orEmpty().filter { it.extension.lowercase() in videoExtensions } }
        val nameTokens = wordsOf(file.nameWithoutExtension)
        val folderTokens = wordsOf(file.parentFile?.name ?: "")
        val language = onlyLanguageOf(nameTokens)?.takeIf { videos.none { it.nameWithoutExtension.equals(file.nameWithoutExtension, ignoreCase = true) } }
            ?: onlyLanguageOf(folderTokens)?.takeIf { videos.isEmpty() }
            ?: return null
        val tokens = nameTokens + folderTokens
        return (listOf(language) + subtitleFlags.filter { it in tokens }).joinToString(".")
    }

    private fun wordsOf(name: String) = decodeIfEncoded(name).lowercase().split(nonLetterPattern).filter { it.isNotBlank() }

    /** The words which say more about a language or a subtitle, but not which language it is. */
    private val languageQualifiers = setOf(
        "simplified", "traditional", "brazilian", "european", "american", "latin", "castilian", "canadian",
        "subs", "sub", "subtitles", "subtitle", "full",
    )

    /** The language if [words] are nothing but one: "english sdh", "simplified chinese", but not "the danish kabomu". */
    private fun onlyLanguageOf(words: List<String>): String? {
        val rest = words.filter { it !in subtitleFlags && it !in languageQualifiers }.ifEmpty { words.filter { it == "latin" } }
        return rest.map { languageNames[it] }.distinct().singleOrNull()
    }

    private val languageFlags = setOf("forced", "sdh", "cc")

    fun extractSubtitleLanguage(file: File): String? {
        val parts = file.nameWithoutExtension.lowercase().split('.')
        // e.g. movie.en.srt, movie.eng.forced.srt
        val languageIndex = parts.indexOfLast { it !in languageFlags }
        if (languageIndex <= 0) return null
        val language = parts[languageIndex]
        if (language.length !in 2..3 || language !in languageCodes) return null
        return (listOf(language) + parts.drop(languageIndex + 1)).joinToString(".")
    }

    fun decodeIfEncoded(name: String): String {
        val decodedName = try {
            if (name.contains("%")) {
                URLDecoder.decode(name, StandardCharsets.UTF_8.toString())
            } else {
                name
            }
        } catch (_: Exception) {
            name
        }
        // a letter O instead of the zero, e.g. "The.Bicobufaf.SO1E01"
        return decodedName.replace(letterOSeasonPattern, "S0").replace("&#039;", "'").replace("&amp;", "&")
    }

    /** Any language in the name or folder, e.g. "en" for "Show - Part 1 English.srt". */
    private fun languageWordOf(file: File): String? {
        val tokens = wordsOf(file.nameWithoutExtension) + wordsOf(file.parentFile?.name ?: "")
        val language = tokens.firstNotNullOfOrNull { languageNames[it] } ?: return null
        return (listOf(language) + subtitleFlags.filter { it in tokens }).joinToString(".")
    }
}

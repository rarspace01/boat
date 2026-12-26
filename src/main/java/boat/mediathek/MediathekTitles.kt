package boat.mediathek

import boat.media.MediaRanking.normalizeTitle

/** Reads the titles of the Mediatheken, like "Karibik - Retro-Folge von 1997 (S10/E01)" of the topic "Some Show". */
internal object MediathekTitles {
    private val numbers = Regex("\\s*\\(S(\\d{1,4})\\s*/\\s*E(\\d{1,4})\\)")
    private val retro = Regex("\\s*[-–]?\\s*Retro-Folge von ((?:19|20)\\d{2}).*$", RegexOption.IGNORE_CASE)
    private val episodePrefix = Regex("^(?:Folge|Episode)\\s+\\d+\\s*[:–-]\\s+", RegexOption.IGNORE_CASE)

    /** Versions with another sound or picture than the programme itself, and what is only about it. */
    private val otherVersion = Regex(
        "audiodeskription|hörfassung|hörfilm|gebärdensprache|klare sprache|\\btrailer\\b|\\bteaser\\b|originalversion|\\(ov\\)|\\bomu\\b|\\bmaking[ -]of\\b",
        RegexOption.IGNORE_CASE,
    )

    data class Parsed(val title: String, val season: Int?, val episode: Int?, val firstShown: Int?)

    fun isOtherVersion(title: String): Boolean = otherVersion.containsMatchIn(title)

    fun parse(rawTitle: String, topic: String): Parsed {
        val number = numbers.find(rawTitle)
        val withoutNumbers = rawTitle.replace(numbers, "").trim()
        val firstShown = retro.find(withoutNumbers)?.groupValues?.get(1)?.toInt()
        val topicPattern = Regex.escape(topic.trim())
        val title = withoutNumbers.replace(retro, "")
            .replace(Regex("^$topicPattern\\s*[:–-]\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+[:–-]\\s+$topicPattern$", RegexOption.IGNORE_CASE), "")
            .replace(episodePrefix, "").trim()
        return Parsed(title.ifEmpty { withoutNumbers }, number?.groupValues?.get(1)?.toInt(), number?.groupValues?.get(2)?.toInt(), firstShown)
    }

    /** The same title, written apart or together, without accents and punctuation. */
    fun isSame(one: String, other: String): Boolean = key(one).let { it.isNotEmpty() && it == key(other) }

    fun key(title: String): String = normalizeTitle(title).replace(" ", "")
}

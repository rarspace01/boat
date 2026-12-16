package boat.releases

/** Tells whether the name of a release says it is one whole season. */
object SeasonRelease {
    private const val SEASON = "(?<![a-z0-9])(?:S|Seasons?[ ._-]*)"

    // "S07", "Season 7", not the season of an episode like "S07E01"
    private val seasonPattern = "(?i)$SEASON([0-9]{1,2})(?![a-z0-9])".toRegex()

    // "S01-S07", "Seasons 1 to 7", "S07 - 13"
    private val rangePattern = "(?i)$SEASON[0-9]{1,2}[ ._]*(?:-|~|&|\\+|,|to|and)[ ._]*(?:S|Season[ ._]*)?[0-9]{1,2}(?![a-z0-9])".toRegex()

    private val episodePattern = "(?i)(?<![a-z0-9])(?:(?:S[0-9]{1,2}[ ._-]*)?(?:E|EP)[ ._]?|Episode[ ._]*)[0-9]{1,4}(?![a-z0-9])".toRegex()

    // "S01E02", "S01E02-E03", "S01E02E03"
    private val episodesPattern = "(?i)(?<![a-z0-9])S(\\d{1,2})E(\\d{1,4})((?:-?E\\d{1,4})*)(?![0-9])".toRegex()
    private val furtherEpisodePattern = "(?i)E(\\d{1,4})".toRegex()

    /** A double episode is at most this long, "S01E01-E99" is no range of 99 episodes. */
    private const val MAX_EPISODES_IN_ONE_FILE = 4

    /**
     * The episodes (season to episode) a file name holds: "S01E02" one, "S01E02-E03" and "S01E02E03" two, nothing
     * for season 0 (specials).
     */
    fun episodesOf(name: String): List<Pair<Int, Int>> {
        val match = episodesPattern.find(name) ?: return emptyList()
        val season = match.groupValues[1].toInt()
        if (season == 0) return emptyList()
        val first = match.groupValues[2].toInt()
        val last = furtherEpisodePattern.findAll(match.groupValues[3]).lastOrNull()?.groupValues?.get(1)?.toInt()
        val episodes = if (last != null && last > first && last - first < MAX_EPISODES_IN_ONE_FILE) first..last else first..first
        return episodes.map { season to it }
    }

    /** True if the file [name] holds this episode, alone ([isEpisode]) or in a double episode like "S01E02-E03". */
    fun holdsEpisode(name: String, season: Int, episode: Int): Boolean =
        isEpisode(name, season, episode) || (season to episode) in episodesOf(name)

    /** True if the name of a release says it is this one episode, "S05E11" or "5x11". */
    fun isEpisode(name: String, season: Int, episode: Int): Boolean =
        "(?i)(?<![a-z0-9])(?:S0*$season[ ._-]?E0*$episode|0*${season}x0*$episode)(?![0-9])".toRegex().containsMatchIn(name)

    // where the title of a release ends: "S05", "S05E11", "5x11", "Season", "Staffel"
    private val titleEndPattern = "(?i)(?<![a-z0-9])(?:S[0-9]{1,2}(?:[ ._-]?E[0-9]{1,4})?|[0-9]{1,2}x[0-9]{2,4}|Seasons?|Staffel)(?![a-z0-9])".toRegex()

    // "[Group] Title - S01E01", the group in front is no part of the title
    private val leadingTagPattern = "^\\s*\\[[^\\]]*]".toRegex()

    // the releases and the databases differ in these: a year, the country of a remake, "and" for "&"
    private val optionalTitleWordPattern = "(?:19|20)[0-9]{2}|us|uk|au|nz|ca|and".toRegex()

    /**
     * True if the title of the release [name], the words in front of its season or episode, is the series [title].
     * A release of a sister series with a longer title ("Dobi Fana S05E11" for "Dobi") also has the season and episode,
     * and every word of the title, but is another series. Years, countries ("US", "UK") and "and" don't count, the
     * releases name them differently than the databases. A name without a season or episode is not accepted.
     */
    fun isOfSeries(name: String, title: String): Boolean {
        val withoutTag = name.replace(leadingTagPattern, "")
        val titleEnd = titleEndPattern.find(withoutTag) ?: return false
        val titleWords = titleWordsOf(title)
        return titleWords.isNotEmpty() && titleWordsOf(withoutTag.substring(0, titleEnd.range.first)) == titleWords
    }

    private fun titleWordsOf(text: String): List<String> =
        ReleaseNames.removeSpecialCharacters(text.lowercase()).split(" ")
            .filter { it.isNotEmpty() && !optionalTitleWordPattern.matches(it) }

    /** Single episodes, several seasons and releases which don't name a season are not accepted. */
    fun isSeason(name: String, season: Int): Boolean {
        if (rangePattern.containsMatchIn(name) || episodePattern.containsMatchIn(name)) return false
        val seasons = seasonPattern.findAll(name).map { it.groupValues[1].toInt() }.toSet()
        return seasons == setOf(season)
    }
}

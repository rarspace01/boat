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

    /** Single episodes, several seasons and releases which don't name a season are not accepted. */
    fun isSeason(name: String, season: Int): Boolean {
        if (rangePattern.containsMatchIn(name) || episodePattern.containsMatchIn(name)) return false
        val seasons = seasonPattern.findAll(name).map { it.groupValues[1].toInt() }.toSet()
        return seasons == setOf(season)
    }
}

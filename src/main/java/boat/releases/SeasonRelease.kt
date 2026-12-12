package boat.releases

/** Tells whether the name of a release says it is one whole season. */
object SeasonRelease {
    private const val SEASON = "(?<![a-z0-9])(?:S|Seasons?[ ._-]*)"

    // "S07", "Season 7", not the season of an episode like "S07E01"
    private val seasonPattern = "(?i)$SEASON([0-9]{1,2})(?![a-z0-9])".toRegex()

    // "S01-S07", "Seasons 1 to 7", "S07 - 13"
    private val rangePattern = "(?i)$SEASON[0-9]{1,2}[ ._]*(?:-|~|&|\\+|,|to|and)[ ._]*(?:S|Season[ ._]*)?[0-9]{1,2}(?![a-z0-9])".toRegex()

    private val episodePattern = "(?i)(?<![a-z0-9])(?:(?:S[0-9]{1,2}[ ._-]*)?(?:E|EP)[ ._]?|Episode[ ._]*)[0-9]{1,4}(?![a-z0-9])".toRegex()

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

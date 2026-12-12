package boat.web

import java.util.Calendar

/** The titles, years, seasons and episodes of what is typed into a search or a list. */
object TitleQueries {
    private val trailingYearPattern = "^(.+?)[\\s.(\\[]+((?:19|20)[0-9]{2})[)\\]]?$".toRegex()

    /**
     * Splits a line of the search list into title and year, a trailing year ("Daca 1984", "Daca (2021)") is used as
     * year. Null for a blank line.
     */
    internal fun splitSearchListEntry(line: String): Pair<String, Int?>? {
        val entry = line.trim()
        if (entry.isEmpty()) return null
        val match = trailingYearPattern.find(entry)
        val year = match?.groupValues?.get(2)?.toInt()?.takeIf { it <= Calendar.getInstance().get(Calendar.YEAR) + 1 }
        return (if (year != null) match.groupValues[1].trim() else entry) to year
    }

    // "S07" or "Season 7" at the end of a line
    private val trailingSeasonPattern = "(?i)^(.+?)[\\s.\\-]+[(\\[]?(?:S([0-9]{2})|Season[\\s.]*([0-9]{1,2}))[)\\]]?$".toRegex()

    /** Splits "Title S07" into the title and the season, null if the line names none. */
    internal fun splitSeason(line: String): Pair<String, Int>? {
        val match = trailingSeasonPattern.find(line.trim()) ?: return null
        val season = (match.groupValues[2].ifEmpty { match.groupValues[3] }).toInt()
        return if (season > 0) match.groupValues[1].trim() to season else null
    }

    // "S05E11", "S05", "Season 5" or "5x11" at the end of a search
    private val trailingSeasonEpisodePattern = ("(?i)^(.+?)[\\s._\\-]+[(\\[]?(?:S([0-9]{1,2})(?:[\\s._\\-]?E([0-9]{1,3}))?|Season[\\s._]*([0-9]{1,2})|([0-9]{1,2})x([0-9]{1,3}))[)\\]]?$").toRegex()

    /** The title, season and episode (if there is one) of a search like "Dobi S05E11" or "Dobi S05", null if it names no season. */
    internal fun splitSeasonEpisode(query: String): Triple<String, Int, Int?>? {
        val match = trailingSeasonEpisodePattern.find(query.trim()) ?: return null
        val groups = match.groupValues
        val season = (groups[2].ifEmpty { groups[4].ifEmpty { groups[5] } }).toInt()
        val episode = groups[3].ifEmpty { groups[6] }.toIntOrNull()
        return if (season > 0 && episode != 0) Triple(groups[1].trim(), season, episode) else null
    }
}

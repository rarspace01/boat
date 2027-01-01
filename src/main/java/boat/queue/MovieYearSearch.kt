package boat.queue

import boat.core.LoggerDelegate
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.releases.SeasonRelease
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.TorrentSearchEngineService

/**
 * Searches a movie again whose releases weren't found with its year: TMDB dates it by its first theatrical release, the
 * releases may be named by another year, and the search engines only compare the text.
 */
class MovieYearSearch(private val torrentSearch: TorrentSearchEngineService, private val mediaProxyService: MediaProxyService) {

    /**
     * The releases [searchString] found. [year] is the one of the movie they were searched with, null if without one.
     * [couldSearch] is false if none were found and one of the searches said nothing.
     */
    class Found(val torrents: List<SearchHit>, val searchString: String, val year: Int?, val couldSearch: Boolean)

    /** Whether one of the [torrents] names the [title] and isn't of another year than [year], else [searchFurther] may find one. */
    fun isFound(torrents: List<SearchHit>, title: String, year: Int): Boolean =
        torrents.any { isOfTheYear(it, year) && SeasonRelease.namesTitle(it.releaseName, title) }

    /**
     * Searches the [movie] with the other years TMDB has for it, then without any. The [title] is the one of the search.
     *
     * Only releases which name the title are returned. If nobody looks at them before one is taken ([isUnattended]) they
     * have to be called exactly like the movie, and say a year at most one off or one TMDB has: without a year, or with
     * more in the title, it might be a remake or a sequel.
     */
    fun searchFurther(movie: MediaItem, title: String, isUnattended: Boolean): Found {
        val year = requireNotNull(movie.year)
        val titles = listOfNotNull(title, movie.originalTitle?.let(::removeSpecialCharacters)?.takeIf { it.isNotBlank() }).distinct()
        val otherYears = mediaProxyService.otherYearsOf(movie)
        val years = otherYears.toSet() + (year - 1..year + 1)
        fun isWanted(hit: SearchHit) =
            if (isUnattended) isSurely(hit.releaseName, titles, years) else titles.any { SeasonRelease.namesTitle(hit.releaseName, it) }

        var couldSearch = true
        otherYears.take(MAX_OTHER_YEARS).forEach { otherYear ->
            val searchString = "$title $otherYear"
            val result = torrentSearch.searchOnly(searchString, null, otherYear) { isWanted(it) && isOfTheYear(it, otherYear) }
            if (result.torrents.isNotEmpty()) return found(result.torrents, searchString, otherYear, year)
            couldSearch = couldSearch && result.couldSearch
        }
        val result = torrentSearch.searchOnly(title, null, year, ::isWanted)
        return if (result.torrents.isNotEmpty()) found(result.torrents, title, null, year)
        else Found(emptyList(), title, null, couldSearch && result.couldSearch)
    }

    private fun found(torrents: List<SearchHit>, searchString: String, year: Int?, movieYear: Int): Found {
        logger.info("nothing found with the year {}, [{}] found {}", movieYear, searchString, torrents.size)
        return Found(torrents, searchString, year, couldSearch = true)
    }

    private fun isOfTheYear(hit: SearchHit, year: Int) = TorrentRating.yearMatchOf(hit.releaseName, year) != TorrentRating.YearMatch.MISMATCH

    /** All years in the [name] count, also one in the future: "Dobi 2049 (2017)" is another movie than "Dobi". */
    private fun isSurely(name: String, titles: List<String>, years: Set<Int>): Boolean {
        val yearsOfTitles = titles.flatMap(::yearsIn).toSet()
        val named = yearsIn(name).filter { it !in yearsOfTitles }
        return named.isNotEmpty() && named.all { it in years } &&
            TorrentRating.releaseKindOf(name)?.first == TorrentRating.ReleaseKind.MOVIE && SeasonRelease.isCalled(name, titles)
    }

    private fun yearsIn(text: String): List<Int> = yearPattern.findAll(text).map { it.value.toInt() }.toList()

    private companion object {
        private val logger by LoggerDelegate()

        /** Each further search takes seconds. */
        private const val MAX_OTHER_YEARS = 2

        private val yearPattern = "(?<![0-9a-zA-Z])(?:19|20)[0-9]{2}(?![0-9a-zA-Z])".toRegex()
    }
}

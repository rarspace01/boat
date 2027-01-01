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
     * The releases found without the year. [year] is the one they are to be rated by, null if none is of a year close to
     * the one of the movie. [couldSearch] is false if the search said nothing.
     */
    class Found(val torrents: List<SearchHit>, val year: Int?, val couldSearch: Boolean)

    /** Whether one of the [torrents] names the [title] and isn't of another year than [year], else [searchFurther] may find one. */
    fun isFound(torrents: List<SearchHit>, title: String, year: Int): Boolean =
        torrents.any { isOfTheYear(it, year) && SeasonRelease.namesTitle(it.releaseName, title) }

    /**
     * Searches the [movie] once more without its year. The [title] is the one of the search.
     *
     * Of the releases which name the title those of a year close to it are taken: at most one off, or one TMDB has for
     * the movie. Only if there is none all of them are. If nobody looks at them before one is taken ([isUnattended]) they
     * need such a year and have to be called exactly like the movie, it might be a remake or a sequel otherwise.
     */
    fun searchFurther(movie: MediaItem, title: String, isUnattended: Boolean): Found {
        val year = requireNotNull(movie.year)
        val titles = listOfNotNull(title, movie.originalTitle?.let(::removeSpecialCharacters)?.takeIf { it.isNotBlank() }).distinct()
        val otherYears = mediaProxyService.otherYearsOf(movie)
        val years = otherYears.toSet() + (year - 1..year + 1)
        val result = torrentSearch.searchOnly(title, null, year) { hit ->
            if (isUnattended) isSurely(hit.releaseName, titles, years) else titles.any { SeasonRelease.namesTitle(hit.releaseName, it) }
        }
        val close = result.torrents.filter { hit -> TorrentRating.releaseYears(hit.releaseName).any { it in years } }
        logger.info("nothing found with the year {}, [{}] found {}, {} of them of {}", year, title, result.torrents.size, close.size, years.sorted())
        if (close.isEmpty()) return Found(result.torrents, null, result.couldSearch)
        // releases of a year of TMDB further away aren't of another movie, they are rated by that year
        val ratedYear = (listOf(year) + otherYears).first { wanted -> close.any { isOfTheYear(it, wanted) } }
        return Found(close, ratedYear, result.couldSearch)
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

        private val yearPattern = "(?<![0-9a-zA-Z])(?:19|20)[0-9]{2}(?![0-9a-zA-Z])".toRegex()
    }
}

package boat.rename

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The fallbacks of the movie search: other release years, original titles, shortened names, spelling variants and
 * names without a year.
 */
internal class MovieMatcherFallbacksTest {

    private val mediaProxyService: MediaProxyService = mockk()
    private val matcher = MovieMatcher(mediaProxyService)

    private fun movie(title: String, year: Int?, originalTitle: String? = null) =
        MediaItem(title, originalTitle = originalTitle, year = year, type = MediaType.Movie, id = "{tmdb-${title.length}}")

    private fun byYear(query: String, year: Int, vararg items: MediaItem) {
        every { mediaProxyService.search(query, year, MediaType.Movie) } returns items.toList()
    }

    private fun byName(query: String, vararg items: MediaItem) {
        every { mediaProxyService.search(query, MediaType.Movie) } returns items.toList()
    }

    private fun movieOf(name: String, year: Int?) = matcher.searchMediaForFile(name, year, MediaType.Movie, isSeriesPath = false)

    @BeforeEach
    fun nothingFound() {
        every { mediaProxyService.search(anyNullable<String>(), anyNullable<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(anyNullable<String>(), any<Int>(), anyNullable<MediaType>()) } returns emptyList()
        every { mediaProxyService.isRereleasedIn(any(), any()) } returns false
    }

    @Test
    fun shouldTakeTheMovieNamedByTheYearItWasInTheTheatersAgain() {
        val original = movie("Kuvelo Darim", 1979)
        byName("Kuvelo Darim", original)
        every { mediaProxyService.isRereleasedIn(original, 2001) } returns true

        assertThat(movieOf("Kuvelo Darim", 2001)).isEqualTo(original)
    }

    @Test
    fun shouldNotTakeAMovieOfTheSameTitleWhichWasNotInTheTheatersInTheYear() {
        byName("Kuvelo Darim", movie("Kuvelo Darim", 1979))

        assertThat(movieOf("Kuvelo Darim", 2001)).isNull()
    }

    @Test
    fun shouldNotTakeAnotherTitleWhichWasInTheTheatersInTheYear() {
        val other = movie("Kuvelo Darim Returns", 1979)
        byName("Kuvelo Darim", other)
        every { mediaProxyService.isRereleasedIn(other, 2001) } returns true

        assertThat(movieOf("Kuvelo Darim", 2001)).isNull()
    }

    @Test
    fun shouldTakeTheResultWithTheNameAndTheYearIfTheYearFindsNothing() {
        val named = MediaItem("Tabopi 1999", type = MediaType.Series, id = "{tvdb-1}")
        every { mediaProxyService.search("Tabopi 1999", null) } returns listOf(named)

        assertThat(matcher.searchMediaForFile("Tabopi", 1999, null, isSeriesPath = false)).isEqualTo(named)
    }

    @Test
    fun shouldFindNothingIfNeitherSearchFindsAnything() {
        assertThat(matcher.searchMediaForFile("Tabopi", 1999, null, isSeriesPath = false)).isNull()
        assertThat(matcher.searchMediaForFile("Tabopi", null, null, isSeriesPath = false)).isNull()
    }

    @Test
    fun shouldTakeAMovieInASeriesFolderWhoseTitleCarriesTheYear() {
        val first = movie("Tabopi", 1999)
        val withYear = movie("Tabopi 1999", 1999)
        every { mediaProxyService.search("Tabopi", 1999, null) } returns listOf(first)
        every { mediaProxyService.search("Tabopi 1999", null) } returns listOf(withYear)

        assertThat(matcher.searchMediaForFile("Tabopi", 1999, null, isSeriesPath = true)).isEqualTo(withYear)
    }

    @Test
    fun shouldTakeTheSameTitleReleasedTwoYearsApart() {
        val later = movie("Kuvelo Darim", 2012)
        byName("Kuvelo Darim", later)

        assertThat(movieOf("Kuvelo Darim", 2010)).isEqualTo(later)
    }

    @Test
    fun shouldTakeTheSameOriginalTitle() {
        val translated = movie("Another Title", 2011, originalTitle = "Kuvelo Darim")
        byName("Kuvelo Darim", translated)

        assertThat(movieOf("Kuvelo Darim", 2010)).isEqualTo(translated)
    }

    @Test
    fun shouldTakeAnOtherTitleOfTheYearSearch() {
        val other = movie("Kuvelo Darim Returns", 2010)
        byYear("Kuvelo Darim", 2010, other)

        assertThat(movieOf("Kuvelo Darim", 2010)).isEqualTo(other)
    }

    @Test
    fun shouldTakeAnAlternativeTitleWithoutAnyCommonWord() {
        val alternative = movie("Something Else Entirely", 2012)
        byName("Kuvelo Darim", alternative)

        assertThat(movieOf("Kuvelo Darim", 2010)).isEqualTo(alternative)
    }

    @Test
    fun shouldIgnoreResultsWithoutAYearOrOfAnotherType() {
        byName("Kuvelo Darim", movie("Kuvelo Darim", null), MediaItem("Kuvelo Darim", year = 2010, type = MediaType.Series))

        assertThat(movieOf("Kuvelo Darim", 2010)).isNull()
    }

    @Test
    fun shouldTakeATitleWhichContainsTheYear() {
        val withYear = movie("Kuvelo 2049", 1982)
        byName("Kuvelo 2049", movie("Kuvelo 2050", 1982), withYear)

        assertThat(movieOf("Kuvelo", 2049)).isEqualTo(withYear)
    }

    @Test
    fun shouldSearchTheDashAndAndVariantsOfAName() {
        val dashless = movie("Akanman", 2010)
        byYear("AkanMan", 2010, dashless)
        assertThat(movieOf("Akan-Man", 2010)).isEqualTo(dashless)

        val ampersand = movie("Mr & Mrs Tavo", 2005)
        byYear("Mr & Mrs Tavo", 2005, ampersand)
        assertThat(movieOf("Mr And Mrs Tavo", 2005)).isEqualTo(ampersand)
    }

    @Test
    fun shouldFindEachPartOfAnAkaName() {
        val second = movie("The Polibokapuku", 2001)
        byName("The Polibokapuku", second)

        assertThat(movieOf("Luro aka The Polibokapuku", 2001)).isEqualTo(second)
    }

    @Test
    fun shouldFindThePartInFrontOfADash() {
        val front = movie("Tosa", 2001)
        byYear("Tosa", 2001, front)

        assertThat(movieOf("Tosa - Sed Fi", 2001)).isEqualTo(front)
    }

    @Test
    fun shouldFindANameWithoutItsLastWords() {
        val shorter = movie("Azesu Hsoc", 2003)
        byYear("Azesu Hsoc", 2003, shorter)

        assertThat(movieOf("Azesu Hsoc Wpatu Avupu", 2003)).isEqualTo(shorter)
    }

    @Test
    fun shouldNotTrimInsideAPhrase() {
        // "Ruza Of" ends with a connector, only "Ruza Of The Pomo" without its last word is searched
        val front = movie("Ruza Of", 2003)
        byYear("Ruza Of", 2003, front)

        assertThat(movieOf("Ruza Of The Pomo Bebe", 2003)).isNull()
    }

    @Test
    fun shouldFindASimilarTitleOfTheShortenedName() {
        val similar = movie("Kozicadu Azilobet Tumba", 1988)
        byYear("Kozicadu Azilo", 1988, similar)
        byYear("Kozicadu Azilobat", 1988, similar)

        assertThat(movieOf("Kozicadu Azilo Tumba", 1988)).isNull()
        assertThat(movieOf("Kozicadu Azilobat Tumba", 1988)).isEqualTo(similar)
    }

    @Test
    fun shouldNotTakeAnotherSequelAsSimilarTitle() {
        byYear("Kozicadu Azilo", 1988, movie("Kozicadu Azilobet II", 1988))

        assertThat(movieOf("Kozicadu Azilobet I Tumba", 1988)).isNull()
    }

    @Test
    fun shouldFindTheWordsWrittenTogether() {
        val together = movie("Gacafidatu Rumo", 2015)
        byYear("Gacafidatu Rumo", 2015, together)

        assertThat(movieOf("Gaca Fidatu Rumo", 2015)).isEqualTo(together)
    }

    @Test
    fun shouldFindAPossessiveWithoutTheApostrophe() {
        val possessive = movie("The Kings Pebo", 2010)
        byYear("The King's Pebo", 2010, possessive)

        assertThat(movieOf("The Kings Pebo", 2010)).isEqualTo(possessive)
    }

    @Test
    fun shouldFindAllPossessivesTogether() {
        val possessive = movie("Rosas Kings Lopo", 2010)
        byYear("Rosa's King's Lopo", 2010, possessive)

        assertThat(movieOf("Rosas Kings Lopo", 2010)).isEqualTo(possessive)
    }

    @Test
    fun shouldFindNothingForTheVariantsOfAnUnknownName() {
        assertThat(movieOf("Rosas Kings Lopo Mitu", 2010)).isNull()
    }

    @Test
    fun shouldTakeTheSameTitleWithoutAYearAndNamesakesWithoutADateLast() {
        val undated = movie("Ezedemid Muf", null)
        val dated = movie("Ezedemid Muf", 1980)
        byName("Ezedemid Muf", undated, dated)

        assertThat(movieOf("Ezedemid Muf", null)).isEqualTo(dated)
    }

    @Test
    fun shouldTakeATitleWithAllWordsOfTheNameWithoutAYear() {
        val longer = movie("Furab Fizapil XV - Kidudecipom", 2016)
        byName("Furab Fizapil", MediaItem("Furab Fizapil", type = MediaType.Series), longer)

        assertThat(movieOf("Furab Fizapil", null)).isEqualTo(longer)
    }

    @Test
    fun shouldTakeASimilarTitleWithoutAYear() {
        val similar = movie("Gutona Pocepi Bomav", 2001)
        byName("Gutona Posepi Bomav", similar)

        assertThat(movieOf("Gutona Posepi Bomav", null)).isEqualTo(similar)
    }

    @Test
    fun shouldDropTheNoiseBehindATitleWithoutAYear() {
        val title = movie("Pevusiza", 2004)
        byName("Pevusiza", title)

        assertThat(movieOf("Pevusiza 1 BD", null)).isEqualTo(title)
        assertThat(movieOf("Pevusiza Part I", null)).isEqualTo(title)
    }

    @Test
    fun shouldOnlyTakeTheSameTitleWithoutTheNoise() {
        byName("Pevusiza", movie("Pevusiza Tolani", 2004))

        assertThat(movieOf("Pevusiza BD", null)).isNull()
    }

    @Test
    fun shouldFindAPossessiveWithoutAYear() {
        val possessive = movie("Oceans 8", 2018)
        byName("Ocean's 8", possessive)

        assertThat(movieOf("Oceans 8", null)).isEqualTo(possessive)
    }

    @Test
    fun shouldFindAMovieByMostOfItsWords() {
        val found = movie("Wodari Kepu Lamosi", 2001)
        byName("Wodari Kepu Lamosi Nobe", MediaItem("Wodari Kepu", type = MediaType.Series), found)

        assertThat(matcher.searchMovieByTitle("Wodari Kepu Lamosi Nobe")).isEqualTo(found)
        assertThat(matcher.searchMovieByTitle("Sapukimim")).isNull()
        assertThat(matcher.searchMovieByTitle("The Sapukimim of an")).isNull()
    }

    @Test
    fun shouldNotFindAMovieWhichSharesTooFewWords() {
        byName("Wodari Kepu Lamosi Nobe", movie("Wodari Other", 2001))

        assertThat(matcher.searchMovieByTitle("Wodari Kepu Lamosi Nobe")).isNull()
    }
}

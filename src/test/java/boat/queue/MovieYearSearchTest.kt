package boat.queue

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.search.TorrentSearchEngineService.SearchResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MovieYearSearchTest {
    private val engines: TorrentSearchEngineService = mockk()
    private val media: MediaProxyService = mockk { every { otherYearsOf(any()) } returns emptyList() }
    private val search = MovieYearSearch(engines, media)
    private val movie = MediaItem("Daca", "Kuvelo", 2021, MediaType.Movie, "{tmdb-5}")

    private fun finds(text: String, vararg names: String, couldSearch: Boolean = true) =
        every { engines.searchOnly(text, any(), any(), any()) } answers {
            SearchResult(names.map { SearchHit(name = it, magnetUri = "magnet:?xt=urn:btih:" + "%040x".format(it.hashCode())) }.filter(arg<(SearchHit) -> Boolean>(3)), couldSearch)
        }

    private fun names(isUnattended: Boolean) = search.searchFurther(movie, "Daca", isUnattended).torrents.map { it.name }

    @Test
    fun `should take the releases of a close year first and all of the title only without them`() {
        finds("Daca", "Daca 1984 1080p", "Daca 1080p", "Daca 2020 1080p", "Kevu 2020 1080p")
        search.searchFurther(movie, "Daca", isUnattended = false).let {
            assertThat(it.torrents.map(SearchHit::name)).containsExactly("Daca 2020 1080p")
            assertThat(it.year).isEqualTo(2021)
        }

        finds("Daca", "Daca 1984 1080p", "Daca 1080p", "Kevu 2020 1080p")
        search.searchFurther(movie, "Daca", isUnattended = false).let {
            assertThat(it.torrents.map(SearchHit::name)).containsExactly("Daca 1984 1080p", "Daca 1080p")
            assertThat(it.year).isNull()
        }
        verify(exactly = 2) { engines.searchOnly(any(), any(), any(), any()) }
    }

    @Test
    fun `should rate the releases of a year of TMDB by that year`() {
        every { media.otherYearsOf(movie) } returns listOf(2020, 2018)
        finds("Daca", "Daca 2018 1080p", "Daca 2016 1080p")

        val found = search.searchFurther(movie, "Daca", isUnattended = true)

        assertThat(found.torrents.map { it.name }).containsExactly("Daca 2018 1080p")
        assertThat(found.year).isEqualTo(2018)
    }

    @Test
    fun `should only take what is surely the movie if nobody looks at it`() {
        finds(
            "Daca", "Daca.2020.1080p.WEB", "Kuvelo 2022 1080p", "Daca 1984 1080p", "Daca 1080p WEB", "Daca 2 2022 1080p", "My Daca 2020 1080p",
            "Daca 2049 2020 1080p", "Daca 2020 S01 1080p", "Kevu 2020 1080p",
        )

        assertThat(names(isUnattended = true)).containsExactly("Daca.2020.1080p.WEB", "Kuvelo 2022 1080p")

        finds("Daca", "Daca 1984 1080p", "Daca 1080p WEB")
        assertThat(names(isUnattended = true)).isEmpty()
    }

    @Test
    fun `should tell that a search said nothing`() {
        finds("Daca", couldSearch = false)

        assertThat(search.searchFurther(movie, "Daca", isUnattended = true).couldSearch).isFalse()
    }
}

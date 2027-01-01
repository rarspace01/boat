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
    fun `should search the years of TMDB first`() {
        every { media.otherYearsOf(movie) } returns listOf(2020, 2019)
        finds("Daca 2020", "Other 2020 1080p")
        finds("Daca 2019", "Daca 2019 1080p")

        val found = search.searchFurther(movie, "Daca", isUnattended = true)

        assertThat(found.torrents.map { it.name }).containsExactly("Daca 2019 1080p")
        assertThat(found.year).isEqualTo(2019)
        verify(exactly = 0) { engines.searchOnly("Daca", any(), any(), any()) }
    }

    @Test
    fun `should only take what is surely the movie if nobody looks at it`() {
        finds(
            "Daca", "Daca.2020.1080p.WEB", "Kuvelo 2022 1080p", "Daca 1984 1080p", "Daca 1080p WEB", "Daca 2 2022 1080p", "My Daca 2020 1080p",
            "Daca 2049 2020 1080p", "Daca 2020 S01 1080p", "Kevu 2020 1080p",
        )

        assertThat(names(isUnattended = true)).containsExactly("Daca.2020.1080p.WEB", "Kuvelo 2022 1080p")
        assertThat(names(isUnattended = false)).contains("Daca 1984 1080p", "Daca 1080p WEB").doesNotContain("Kevu 2020 1080p")
    }

    @Test
    fun `should tell that a search said nothing`() {
        every { media.otherYearsOf(movie) } returns listOf(2020)
        finds("Daca 2020", couldSearch = false)
        finds("Daca")

        assertThat(search.searchFurther(movie, "Daca", isUnattended = true).couldSearch).isFalse()
    }
}

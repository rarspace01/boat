package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Date

internal class YTSParsingTest {

    private val httpHelper: HttpHelper = mockk()

    private fun source(hash: String, sizeBytes: Long, seeds: Int) =
        """{"hash":"$hash","seeds":$seeds,"peers":3,"size":"${sizeBytes / 1024 / 1024} MB","size_bytes":$sizeBytes,
            "date_uploaded_unix":1700000000}"""

    private fun movie(title: String, year: Int, vararg sources: String) =
        """{"title":"$title","year":$year,"torrents":[${sources.joinToString(",")}]}"""

    private fun answer(page1: String, page2: String = """{"data":{"movie_count":0}}""") {
        every { httpHelper.getPage(any()) } returns """{"data":{"movie_count":0}}"""
        every { httpHelper.getPage(match { it.contains("page=1&") }) } returns page1
        every { httpHelper.getPage(match { it.contains("page=2&") }) } returns page2
    }

    @Test
    fun shouldTakeTheLargestTorrentOfAMovie() {
        answer(
            """{"data":{"movies":[${
                movie(
                    "The Osugol", 2020,
                    source("AAAA", 1_048_576, 4),
                    source("BBBB", 2_097_152, 9),
                    source("CCCC", 524_288, 20),
                )
            }]}}"""
        )

        val torrents = YTS(httpHelper).searchTorrents("Osugol")

        val torrent = torrents.single()
        assertThat(torrent.name).isEqualTo("The Osugol 2020")
        assertThat(torrent.magnetUri).startsWith("magnet:?xt=urn:btih:bbbb&dn=")
        assertThat(torrent.seeder).isEqualTo(9)
        assertThat(torrent.leecher).isEqualTo(3)
        assertThat(torrent.sizeInMB).isEqualTo(2.0)
        assertThat(torrent.size).isEqualTo("2 MB")
        assertThat(torrent.isVerified).isTrue
        assertThat(torrent.date).isEqualTo(Date(1_700_000_000_000L))
        assertThat(torrent.source).isEqualTo("Y")
    }

    @Test
    fun shouldAskForTheEncodedSearchSortedBySeeds() {
        answer("""{"data":{"movies":[]}}""")

        YTS(httpHelper).searchTorrents("The Osugol")

        verify {
            httpHelper.getPage("https://movies-api.accel.li/api/v2/list_movies.json?limit=50&page=1&query_term=The+Osugol&sort_by=seeds")
        }
    }

    @Test
    fun shouldFindNothingOnPagesWithoutMovies() {
        val engine = YTS(httpHelper)

        for (page in listOf("""{"data":{"movie_count":0}}""", """{"status":"error"}""", "[]", "\"text\"", "not json {")) {
            answer(page)
            assertThat(engine.searchTorrents("Osugol")).describedAs(page).isEmpty()
        }
    }

    @Test
    fun shouldSkipAMovieWhichCanNotBeRead() {
        answer(
            """{"data":{"movies":[{"title":"Broken","year":2000},${
                movie("The Osugol", 2020, source("AAAA", 1_048_576, 4))
            }]}}"""
        )

        assertThat(YTS(httpHelper).searchTorrents("Osugol").map { it.name }).containsExactly("The Osugol 2020")
    }

    @Test
    fun shouldContinueOnTheNextPage() {
        answer(
            """{"data":{"movies":[${movie("The Osugol", 2020, source("AAAA", 1_048_576, 4))}]}}""",
            """{"data":{"movies":[${movie("The Osugol Two", 2022, source("DDDD", 1_048_576, 2))}]}}""",
        )

        assertThat(YTS(httpHelper).searchTorrents("Osugol").map { it.name })
            .containsExactly("The Osugol 2020", "The Osugol Two 2022")
    }
}

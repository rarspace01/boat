package boat.media

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MediaProxyServiceImdbIdTest {

    private val tmdb: TheMovieDataBaseService = mockk()
    private val tvdb: TheTVDBService = mockk()
    private val service = MediaProxyService(tmdb, tvdb)

    @Test
    fun shouldAskTmdbOnceForATmdbId() {
        every { tmdb.imdbId("12") } returns "tt0123456"

        repeat(2) { assertThat(service.seriesImdbIdOf("{tmdb-12}", MediaType.Series)).isEqualTo("tt0123456") }

        verify(exactly = 1) { tmdb.imdbId("12") }
    }

    @Test
    fun shouldTakeTheImdbIdOfATvdbSeriesFromTvdb() {
        every { tvdb.findById("34") } returns MediaItem("The Osugol", type = MediaType.Series).apply { imdbId = "tt0123456" }

        assertThat(service.seriesImdbIdOf("{tvdb-34}", MediaType.Series)).isEqualTo("tt0123456")
    }

    @Test
    fun shouldReadTheImdbIdOfTvdbAnswers() {
        val remoteIds = """[{"id":"x","sourceName":"Official Website"},{"id":"tt0123456","sourceName":"IMDB"}]"""
        val parser = TheTVDBService(mockk())

        assertThat(parser.parseResponsePage("""{"data":[{"name":"The Osugol","type":"series","remote_ids":$remoteIds}]}""")!!.single().imdbId)
            .isEqualTo("tt0123456")
        assertThat(parser.parseSeriesPage("""{"data":{"id":34,"name":"The Osugol","remoteIds":$remoteIds}}""")!!.imdbId)
            .isEqualTo("tt0123456")
    }

    @Test
    fun shouldGiveUpWithoutWhatItNeeds() {
        assertThat(service.seriesImdbIdOf(null, MediaType.Movie)).isNull()
        assertThat(service.seriesImdbIdOf("{tmdb-12}", null)).isNull()
        assertThat(service.seriesImdbIdOf("{tmdb-12}", MediaType.Movie)).isNull()
        assertThat(service.seriesImdbIdOf("{tvdb-34}", MediaType.Movie)).isNull()
    }
}

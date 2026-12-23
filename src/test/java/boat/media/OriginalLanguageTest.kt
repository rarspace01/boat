package boat.media

import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class OriginalLanguageTest {

    @TempDir
    lateinit var dir: File

    private val tmdb: TheMovieDataBaseService = mockk()
    private val tvdb: TheTVDBService = mockk()
    private fun media() = MediaProxyService(tmdb, tvdb, File(dir, "cache").path)
    private fun item(id: String, type: MediaType, language: String?) = MediaItem("Dobi", type = type, id = id).apply { originalLanguage = language }

    @Test
    fun `should read the codes of both databases`() {
        assertThat(listOf("ja", "jpn", "EN", "cn", "deu", "nob", "zxx", "xx", "", null).map(OriginalLanguage::code))
            .containsExactly("ja", "ja", "en", "zh", "de", "no", null, null, null, null)
        val http: HttpHelper = mockk(relaxed = true)
        assertThat(TheMovieDataBaseService(http).parseDetailsPage("""{"id":2,"title":"Kebi","original_title":"Kebi","original_language":"de"}""", MediaType.Movie)?.originalLanguage).isEqualTo("de")
        assertThat(TheTVDBService(http).parseSeriesPage("""{"data":{"id":1,"name":"Dobi","originalLanguage":"jpn"}}""")?.originalLanguage).isEqualTo("ja")
        assertThat(TheTVDBService(http).parseOriginalLanguage("""{"data":{"id":1,"originalLanguage":"kor"}}""")).isEqualTo("ko")
        assertThat(TheTVDBService(http).parseOriginalLanguage("""{"status":"failure"}""")).isNull()
    }

    @Test
    fun `should ask once for a title and keep the language over a restart`() {
        every { tvdb.findById("1") } returns item("{tvdb-1}", MediaType.Series, "ja")
        every { tmdb.findById("1", MediaType.Movie) } returns item("{tmdb-1}", MediaType.Movie, "fr")
        every { tvdb.movieOriginalLanguage("1") } returns "ko"
        val media = media()

        assertThat(media.originalLanguageOf("{tvdb-1}", MediaType.Series)).isEqualTo("ja")
        assertThat(media.originalLanguageOf("{tmdb-1}", MediaType.Movie)).isEqualTo("fr")
        // an id of a movie at TVDB is another title among the series
        assertThat(media.originalLanguageOf("{tvdb-1}", MediaType.Movie)).isEqualTo("ko")
        media.saveCache(force = true)

        assertThat(media().originalLanguageOf("{tvdb-1}", MediaType.Series)).isEqualTo("ja")
        verify(exactly = 1) { tvdb.findById("1") }
        assertThat((MediaCacheKey.parse("language:Movie:{tmdb-1}") as MediaCacheKey.OriginalLanguage).remoteMediaId).isEqualTo("{tmdb-1}")
        // a series with the id of the movie is still found
        every { tmdb.findById("1", MediaType.Series) } returns item("{tmdb-1}", MediaType.Series, "es")
        assertThat(media.findByRemoteMediaId("{tmdb-1}", mediaType = MediaType.Series)?.type).isEqualTo(MediaType.Series)
        assertThat(media.originalLanguageOf("{tmdb-1}", MediaType.Series)).isEqualTo("es")
    }

    @Test
    fun `should tell nothing if the database doesn't`() {
        every { tvdb.findById(any()) } throws RuntimeException("down")
        every { tmdb.findById(any(), any()) } returns item("{tmdb-5}", MediaType.Series, null)

        val media = media()
        repeat(2) {
            assertThat(media.originalLanguageOf("{tvdb-5}", MediaType.Series)).isNull()
            assertThat(media.originalLanguageOf("{tmdb-5}", MediaType.Series)).isNull()
        }
        // an outage is asked again, a title without a language isn't
        verify(exactly = 2) { tvdb.findById("5") }
        verify(exactly = 1) { tmdb.findById("5", MediaType.Series) }
        assertThat(media().originalLanguageOf("no id", MediaType.Series)).isNull()
    }
}

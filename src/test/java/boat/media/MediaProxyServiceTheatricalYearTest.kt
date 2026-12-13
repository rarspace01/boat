package boat.media

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal class MediaProxyServiceTheatricalYearTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()

    private fun service(tempDir: Path) = MediaProxyService(tmdbService, tvdbService, tempDir.resolve("cache").toString())

    private val movie = MediaItem("Ivakisaka", "Ivakisaka", 1983, MediaType.Movie, "{tmdb-764}")

    @Test
    fun shouldTellTheYearsUpToThreeYearsBeforeTheTmdbYearAndAskOnlyOnce(@TempDir tempDir: Path) {
        every { tmdbService.movieTheatricalYears("764") } returns listOf(1975, 1981, 1982, 1983, 1990)
        val service = service(tempDir)

        assertThat(service.theatricalYearsOf(movie)).containsExactly(1981, 1982, 1983)
        assertThat(service.theatricalYearsOf(movie)).containsExactly(1981, 1982, 1983)
        verify(exactly = 1) { tmdbService.movieTheatricalYears("764") }
    }

    @Test
    fun shouldTellNothingForSeriesTvdbMoviesAndFailingLookups(@TempDir tempDir: Path) {
        val service = service(tempDir)
        every { tmdbService.movieTheatricalYears(any()) } throws RuntimeException("down")

        assertThat(service.theatricalYearsOf(movie.copy(type = MediaType.Series))).isEmpty()
        assertThat(service.theatricalYearsOf(movie.copy(id = "{tvdb-5}"))).isEmpty()
        assertThat(service.theatricalYearsOf(movie)).isEmpty()
    }

    @Test
    fun shouldTellALaterTheatricalReleaseAsReRelease(@TempDir tempDir: Path) {
        every { tmdbService.movieTheatricalYears("764") } returns listOf(1981, 1983, 2001)
        val service = service(tempDir)

        assertThat(service.isRereleasedIn(movie, 2001)).isTrue()
        assertThat(service.isRereleasedIn(movie, 2002)).isFalse()
        // the premiere is no re-release
        assertThat(service.isRereleasedIn(movie, 1981)).isFalse()
        verify(exactly = 1) { tmdbService.movieTheatricalYears("764") }
    }
}

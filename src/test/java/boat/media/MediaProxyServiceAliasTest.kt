package boat.media

import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MediaProxyServiceAliasTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()
    private lateinit var mediaProxyService: MediaProxyService

    @BeforeEach
    fun setUp(@TempDir tempDir: Path) {
        clearMocks(tmdbService, tvdbService)
        mediaProxyService = MediaProxyService(tmdbService, tvdbService, tempDir.resolve("mediaProxyCache").toString())
    }

    private fun hellGirl(year: Int, title: String, aliases: List<String>) =
        MediaItem(title, "地獄少女", year, MediaType.Series, "{tvdb-79106}").apply { this.aliases = aliases }

    @Test
    fun `a series that only matches under its alias is kept`() {
        val series = hellGirl(2005, "Hell Girl", listOf("Jigoku Shoujo", "Hell Girl: Two Mirrors"))
        every { tmdbService.search("Jigoku Shoujo") } returns emptyList()
        every { tvdbService.search("Jigoku Shoujo") } returns listOf(series)

        assertThat(mediaProxyService.search("Jigoku Shoujo", MediaType.Series)).containsExactly(series)
    }

    @Test
    fun `the exact alias wins over the alias with an extra word`() {
        val firstSeason = hellGirl(2005, "Hell Girl", listOf("Jigoku Shoujo"))
        val secondSeason = hellGirl(2006, "Hell Girl (2006)", listOf("Jigoku Shoujo (2006)"))
        every { tmdbService.search("Jigoku Shoujo") } returns emptyList()
        every { tvdbService.search("Jigoku Shoujo") } returns listOf(secondSeason, firstSeason)

        assertThat(mediaProxyService.search("Jigoku Shoujo", MediaType.Series)).startsWith(firstSeason)
    }

    @Test
    fun `an alias that only shares a word with the query does not match`() {
        val kitchen = MediaItem("Hell's Kitchen (US)", "Hell's Kitchen", 2005, MediaType.Series, "{tvdb-74897}")
            .apply { aliases = listOf("Gordon Ramsays Hoellenkueche", "Hell's Kitchen") }
        every { tmdbService.search("Ramsays") } returns emptyList()
        every { tvdbService.search("Ramsays") } returns listOf(kitchen)

        assertThat(mediaProxyService.search("Ramsays", MediaType.Series)).isEmpty()
    }

    @Test
    fun `a result that matches neither title nor alias is still dropped`() {
        val unrelated = hellGirl(2005, "Hell Girl", listOf("Hell Girl: Two Mirrors"))
        every { tmdbService.search("Jigoku Shoujo") } returns emptyList()
        every { tvdbService.search("Jigoku Shoujo") } returns listOf(unrelated)

        assertThat(mediaProxyService.search("Jigoku Shoujo", MediaType.Series)).isEmpty()
    }

    @Test
    fun `an item of an older cache without aliases still matches its title`() {
        val series = MediaItem("Hell Girl", "地獄少女", 2005, MediaType.Series, "{tvdb-79106}")
        every { tmdbService.search("Hell Girl") } returns emptyList()
        every { tvdbService.search("Hell Girl") } returns listOf(series)

        assertThat(mediaProxyService.search("Hell Girl", MediaType.Series)).containsExactly(series)
    }
}

package boat.mediathek

import boat.core.HttpHelper
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.media.TheTVDBService.EpisodeTitle
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MediathekSearchTest {

    private val httpHelper: HttpHelper = mockk()
    private val media: MediaProxyService = mockk()
    private val search = MediathekSearch(httpHelper, media)

    private fun result(title: String, topic: String = "Kolu Pabi", channel: String = "ZDF", url: String = "https://nrodlzdf-a.akamaihd.net/a_3360k_p36v17.mp4", hd: String = "", subtitle: String = "") =
        """{"channel":"$channel","topic":"$topic","title":"$title","description":"","timestamp":1700000000,"duration":5400,"size":1048576000,
            "url_subtitle":"$subtitle","url_video":"$url","url_video_hd":"$hd","id":"1"}"""

    private fun answers(vararg results: String) {
        every { httpHelper.getPage(MediathekSearch.API_URL, any(), null, any()) } returns """{"err":null,"result":{"results":[${results.joinToString(",")}]}}"""
    }

    @Test
    fun shouldFindTheEpisodesOfASeries() {
        every { media.episodeTitles("{tvdb-1}") } returns listOf(EpisodeTitle(1, 1, listOf("Alu")), EpisodeTitle(1, 2, listOf("Belo")))
        answers(
            result("Belo (S02/E01)", hd = "https://nrodlzdf-a.akamaihd.net/a_6660k_p37v17.mp4", subtitle = "https://utstreaming.zdf.de/a.xml"),
            result("Belo (S02/E01) (Audiodeskription)"),
            result("Belo (S02/E01)", channel = "3Sat"),
            result("Something else", topic = "Kolu Pabi - the talk"),
            result("Stream", url = "https://nrodlzdf-a.akamaihd.net/master.m3u8"),
            result("Elsewhere", url = "https://evil.example/a.mp4"),
        )

        val found = search.search("Kolu Pabi", MediaType.Series, "{tvdb-1}")

        assertThat(found.hits).hasSize(1)
        val hit = found.hits.single()
        assertThat(hit.episode?.episode).isEqualTo(2)
        assertThat(hit.entry.height).isEqualTo(1080)
        assertThat(hit.entry.subtitleUrl).isEqualTo("https://utstreaming.zdf.de/a.xml")
        assertThat(hit.entry.sizeInMB).isEqualTo(2000.0)
        assertThat(search.search("Kolu Pabi", MediaType.Series, "{tvdb-1}", 1, 1).hits).isEmpty()
    }

    @Test
    fun shouldFindAMovieByItsTitleOnly() {
        answers(result("Kolu Pabi", topic = "Movies"), result("Kolu Pabi returns", topic = "Movies"))

        assertThat(search.search("Kolu Pabi (2020)", MediaType.Movie, "{tmdb-1}").hits).singleElement().extracting { it.entry.title }.isEqualTo("Kolu Pabi")
    }

    @Test
    fun shouldTellAFailureFromNothingFound() {
        answers()
        assertThat(search.search("Kolu", MediaType.Movie, null).couldSearch).isTrue()
        every { httpHelper.getPage(any(), any(), null, any()) } returns ""
        assertThat(search.search("Kolu", MediaType.Movie, null).couldSearch).isFalse()
    }

    @Test
    fun shouldReadTheTitles() {
        assertThat(MediathekTitles.parse("Alu - Retro-Folge von 1997 (S10/E02)", "Kolu Pabi")).isEqualTo(MediathekTitles.Parsed("Alu", 10, 2, 1997))
        assertThat(MediathekTitles.parse("Kolu Pabi: Folge 12: Alu", "Kolu Pabi").title).isEqualTo("Alu")
        assertThat(MediathekTitles.parse("Alu - Kolu Pabi", "Kolu Pabi").title).isEqualTo("Alu")
        assertThat(MediathekTitles.parse("Kolu Pabi", "Kolu Pabi").title).isEqualTo("Kolu Pabi")
    }

    @Test
    fun shouldNameTheDownloadLikeARelease() {
        assertThat(MediathekSearch.releaseName("Kolu & Pabi: Süd", 1981, 1, 110, 1080)).isEqualTo("Kolu.Pabi.Süd.S01E110.German.1080p.WEB")
        assertThat(MediathekSearch.releaseName("Kolu (2020)", 2020, null, null, null)).isEqualTo("Kolu.2020.German.WEB")
    }
}

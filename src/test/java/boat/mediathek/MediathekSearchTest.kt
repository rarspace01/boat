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
    private val media: MediaProxyService = mockk {
        every { germanTitles(any(), any()) } returns emptyList()
        every { originalLanguageOf(any(), any()) } returns null
    }
    private val search = MediathekSearch(httpHelper, media)

    private fun result(title: String, topic: String = "Kolu Pabi", channel: String = "ZDF", url: String = "https://nrodlzdf-a.akamaihd.net/a_3360k_p36v17.mp4", hd: String = "", subtitle: String = "", seconds: Int = 5400) =
        """{"channel":"$channel","topic":"$topic","title":"$title","description":"","timestamp":1700000000,"duration":$seconds,"size":1048576000,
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
    fun shouldFindAMovieByItsGermanTitle() {
        every { media.germanTitles("{tmdb-1}", MediaType.Movie) } returns listOf("Agent Kolu - Der Pabi", "Der Pabi")
        val body = io.mockk.slot<String>()
        every { httpHelper.getPage(MediathekSearch.API_URL, capture(body), null, any()) } returns """{"result":{"results":[${listOf(
            result("Agent Kolu - Der Pabi", topic = "Agent Kolu"), result("Agent Kolu - Der Pabi (Audiodeskription)", topic = "Agent Kolu"),
            result("Agent Kolu - Der Pabi", topic = "Movies", channel = "3Sat"),
            result("Agent Kolu - Der andere", topic = "Agent Kolu"),
        ).joinToString(",")}]}}"""

        assertThat(search.search("The Pabi", MediaType.Movie, "{tmdb-1}").hits.map { it.entry.title }).containsExactly("Der Pabi")
        assertThat(body.captured).contains("\"The Pabi\"", "\"Der Pabi\"", "\"Agent Kolu - Der Pabi\"")
    }

    @Test
    fun shouldPreferTheOriginalLanguage() {
        val german = result("Kolu", subtitle = "https://utstreaming.zdf.de/a.xml")
        val english = result("Kolu (Englisch)")
        fun languages(original: String?, vararg results: String): List<Pair<String, Boolean>> {
            every { media.originalLanguageOf("{tmdb-1}", MediaType.Movie) } returns original
            answers(*results)
            return search.search("Kolu", MediaType.Movie, "{tmdb-1}").hits.map { it.entry.language to it.isDubbed }
        }

        assertThat(languages("en", german, english)).containsExactly("en" to false)
        // with the German subtitles, the video is equally long
        assertThat(search.search("Kolu", MediaType.Movie, "{tmdb-1}").hits.single().entry.subtitleUrl).isEqualTo("https://utstreaming.zdf.de/a.xml")
        assertThat(languages("en", german)).containsExactly("de" to true)
        assertThat(languages("de", german, english)).containsExactly("de" to false)
        assertThat(languages("fr", german, english)).containsExactly("de" to true)
        assertThat(languages("fr", german, result("Kolu (Originalversion)"))).containsExactly(MediathekLanguage.ORIGINAL to false)
        assertThat(languages(null, german, english)).containsExactlyInAnyOrder("de" to false, "en" to false)
        // another length: the subtitles don't fit
        assertThat(languages("en", german, result("Kolu (Englisch)", seconds = 5420))).containsExactly("en" to false)
        assertThat(search.search("Kolu", MediaType.Movie, "{tmdb-1}").hits.single().entry.subtitleUrl).isNull()
    }

    @Test
    fun shouldLeaveOutARemakeOfAnotherYear() {
        answers(result("Kolu - Spielfilm, Frankreich/Italien 1990"), result("Kolu - Spielfilm, USA 2019"), result("Kolu - Spielfilm, Irland/"))

        assertThat(search.search("Kolu", MediaType.Movie, null, year = 1991).hits.map { it.entry.madeIn }).containsExactlyInAnyOrder(listOf(1990), emptyList())
        assertThat(search.search("Kolu", MediaType.Movie, null).hits).hasSize(3)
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
        assertThat(MediathekTitles.parse("Alu - Retro-Folge von 1997 (S10/E02)", "Kolu Pabi")).isEqualTo(MediathekTitles.Parsed("Alu", 10, 2, 1997, "Alu - Retro-Folge von 1997"))
        assertThat(MediathekTitles.parse("Kolu - Final Cut - Spielfilm, USA 1979/2019", "Films")).isEqualTo(MediathekTitles.Parsed("Kolu - Final Cut", null, null, null, madeIn = listOf(1979, 2019)))
        assertThat(MediathekTitles.parse("Kolu (2019)", "Films").madeIn).containsExactly(2019)
        listOf("Kolu (AD)", "Kolu (Originalversion mit Untertitel)", "Kolu (mit Untertitel)").forEach { assertThat(MediathekTitles.isOtherVersion(it)).describedAs(it).isTrue() }
        assertThat(MediathekTitles.parse("Kolu Pabi: Folge 12: Alu", "Kolu Pabi").title).isEqualTo("Alu")
        assertThat(MediathekTitles.parse("Alu - Kolu Pabi", "Kolu Pabi").title).isEqualTo("Alu")
        assertThat(MediathekTitles.parse("Kolu Pabi", "Kolu Pabi").title).isEqualTo("Kolu Pabi")
    }

    @Test
    fun shouldNameTheDownloadLikeARelease() {
        assertThat(MediathekSearch.releaseName("Kolu & Pabi: Süd", 1981, 1, 110, 1080)).isEqualTo("Kolu.Pabi.Süd.S01E110.German.1080p.WEB")
        assertThat(MediathekSearch.releaseName("Kolu (2020)", 2020, null, null, null)).isEqualTo("Kolu.2020.German.WEB")
        assertThat(MediathekSearch.releaseName("Kolu", 2020, null, null, 720, "de", isDubbed = true)).isEqualTo("Kolu.2020.German.720p.WEB.dub-de")
        assertThat(MediathekSearch.releaseName("Kolu", 2020, null, null, 720, "en")).isEqualTo("Kolu.2020.English.720p.WEB")
    }
}

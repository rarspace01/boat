package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SubvaultSubtitlesTest {

    private val shows = """{"shows":[{"id":"show1","name":"Dobi","nbSeasons":2,"seasons":[1,2],"tvDbId":123,"tmdbId":5,"slug":"dobi"}]}"""

    private fun subtitles(vararg entries: String) = """{"matchingSubtitles":[${entries.joinToString(",")}],"episode":{"season":1,"number":2,"title":"Pilot","show":"Dobi"}}"""

    private fun entry(id: String, version: String, completed: Boolean = true, hearingImpaired: Boolean = false, uri: String = "/subtitles/download/$id") =
        """{"subtitleId":"$id","version":"$version","completed":$completed,"hearingImpaired":$hearingImpaired,"corrected":true,"hd":true,""" +
                """"downloadUri":"$uri","language":"English","downloadCount":42,"source":"Addic7ed","qualities":["1080p"]}"""

    private var subtitleAnswer = HttpHelper.PageResponse(200, subtitles(entry("a", "WEB-GRP"), entry("b", "BluRay-OTHER", hearingImpaired = true), entry("c", "x", completed = false)))
    private var showAnswer = HttpHelper.PageResponse(200, shows)

    private val transport = FakeProviderTransport({ request ->
        if ("/shows/external/tvdb/" in request.url) showAnswer else subtitleAnswer
    }, { HttpHelper.BinaryResponse(200, "1\n00:00:01,000 --> 00:00:02,000\nHello\n".toByteArray()) })

    private val subvault = SubvaultSubtitles(transport, TestHosters.noRateLimit("subvault-test"))

    private val episode = SubtitleQuery.EpisodeByTvdb(123, 1, 2, null)

    @Test
    fun `should find the subtitles of an episode by the TVDB id of its series`() {
        val search = subvault.searchById(episode, listOf("en")) as SubtitleSearch.Found

        assertThat(transport.sent.map { it.url }).containsExactly(
            "https://api.subvault.tv/shows/external/tvdb/123",
            "https://api.subvault.tv/subtitles/get/show1/1/2/English",
        )
        // the ones not completed yet are left out
        assertThat(search.matches.map { it.release }).containsExactly("WEB-GRP", "BluRay-OTHER")
        val first = search.matches.first()
        assertThat(first.url).isEqualTo("https://api.subvault.tv/subtitles/download/a")
        assertThat(first.hashMatch).isFalse()
        assertThat(first.provider).isEqualTo("subvault")
        assertThat(first.downloadCount).isEqualTo(42)
        assertThat(first.feature).isEqualTo("Dobi S01E02")
        assertThat(search.matches[1].hearingImpaired).isTrue()
    }

    @Test
    fun `should ask for a series once and name the languages as Subvault does`() {
        subvault.searchById(episode, listOf("de", "pt", "xx"))
        subvault.searchById(episode.copy(episode = 3), listOf("en"))

        assertThat(transport.sent.map { it.url.removePrefix(SubvaultSubtitles.BASE_URL) }).containsExactly(
            "/shows/external/tvdb/123",
            "/subtitles/get/show1/1/2/German",
            "/subtitles/get/show1/1/2/Portuguese",
            "/subtitles/get/show1/1/3/English",
        )
        assertThat(SubvaultSubtitles.subtitlesUrl("s", 1, 2, "Chinese (Simplified)")).endsWith("/s/1/2/Chinese%20%28Simplified%29")
    }

    @Test
    fun `should have nothing for a series it doesn't know, nor for movies`() {
        showAnswer = HttpHelper.PageResponse(404, "")

        assertThat((subvault.searchById(episode, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()
        assertThat((subvault.searchById(episode, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()
        assertThat((subvault.searchById(SubtitleQuery.Movie(5), listOf("en")) as SubtitleSearch.Found).matches).isEmpty()
        // the series it doesn't know is not asked for again
        assertThat(transport.sent).hasSize(1)
    }

    @Test
    fun `should fail while Subvault still fetches the subtitles, and leave out downloads elsewhere`() {
        subtitleAnswer = HttpHelper.PageResponse(423, "")
        assertThat(subvault.searchById(episode, listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)

        subtitleAnswer = HttpHelper.PageResponse(404, "")
        assertThat((subvault.searchById(episode, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()

        subtitleAnswer = HttpHelper.PageResponse(200, subtitles(entry("a", "x", uri = "https://example.com/a.srt")))
        assertThat((subvault.searchById(episode, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()
    }

    @Test
    fun `should fetch only from Subvault`() {
        assertThat(subvault.fetch("https://api.subvault.tv/subtitles/download/a")).isInstanceOf(Fetched.File::class.java)
        assertThat(subvault.fetch("http://api.subvault.tv/subtitles/download/a")).isInstanceOf(Fetched.Failed::class.java)
        assertThat(subvault.fetch("https://api.subvault.tv.example.com/a")).isInstanceOf(Fetched.Failed::class.java)
        assertThat(transport.fetched).hasSize(1)
    }
}

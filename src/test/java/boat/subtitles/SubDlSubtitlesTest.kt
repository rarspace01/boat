package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class SubDlSubtitlesTest {

    private fun subtitle(
        release: String, language: String = "EN", season: Int? = null, episode: Int? = null, fullSeason: Boolean = false,
        hi: Boolean = false, url: String = "/subtitle/1-${release.hashCode()}.zip", from: Int? = null, to: Int? = null,
    ) = """{"release_name":"$release","name":"SUBDL::$release.zip","lang":"x","author":"a","url":"$url","subtitlePage":"/s/x",""" +
            """"season":${season ?: "null"},"episode":${episode ?: "null"},"language":"$language","hi":$hi,"full_season":$fullSeason,""" +
            """"episode_from":${from ?: "null"},"episode_end":${to ?: "null"}}"""

    private fun answer(vararg subtitles: String) = HttpHelper.PageResponse(200,
        """{"status":true,"results":[{"sd_id":1,"type":"tv","name":"Dobi","imdb_id":"tt0000042","tmdb_id":77,"year":2020}],""" +
                """"subtitles":[${subtitles.joinToString(",")}]}""")

    private var searchAnswer = answer(subtitle("Dobi.S01E02.WEB-GRP", season = 1, episode = 2))
    private var fileAnswer: () -> HttpHelper.BinaryResponse? = { HttpHelper.BinaryResponse(200, zip("Dobi.S01E02.WEB-GRP.srt" to "1\n00:00:01,000 --> 00:00:02,000\nHi\n")) }
    private val transport = FakeProviderTransport({ searchAnswer }, { fileAnswer() })
    private val subDl = SubDlSubtitles("secret-key", transport, TestHosters.noRateLimit("subdl-test"))

    private val episode = SubtitleQuery.EpisodeByTmdb(77, 1, 2)

    private fun zip(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> files.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() } }
    }.toByteArray()

    @Test
    fun `should ask by the id of the movie or the series with the key`() {
        assertThat(subDl.searchUrl(SubtitleQuery.Movie(5), listOf("EN", "DE"))).isEqualTo(
            "https://api.subdl.com/api/v1/subtitles?api_key=secret-key&languages=DE,EN&subs_per_page=30&releases=1&type=movie&tmdb_id=5")
        assertThat(subDl.searchUrl(episode, listOf("EN"))).endsWith("&type=tv&tmdb_id=77&season_number=1&episode_number=2")
        assertThat(subDl.searchUrl(SubtitleQuery.EpisodeByTvdb(123, 3, 4, "tt42"), listOf("EN"))).endsWith("&type=tv&imdb_id=tt0000042&season_number=3&episode_number=4")
        // OpenSubtitles knows the series of TheTVDB by its IMDb id, SubDL as well; without one it can't be asked
        assertThat(subDl.searchUrl(SubtitleQuery.EpisodeByTvdb(123, 3, 4, null), listOf("EN"))).isNull()
        assertThat(SubDlSubtitles.code("de")).isEqualTo("DE")
        assertThat(SubDlSubtitles.code("xx")).isNull()
    }

    @Test
    fun `should find the subtitles of the episode, not of others nor the season packs`() {
        searchAnswer = answer(
            subtitle("Dobi.S01E02.WEB-GRP", season = 1, episode = 2, hi = true),
            subtitle("Dobi.S01E02.HDTV-OTHER", language = "DE"),
            subtitle("Dobi.S01E03.WEB-GRP", season = 1, episode = 3),
            subtitle("Dobi.S01.WEB-GRP", season = 1, fullSeason = true),
            subtitle("Dobi.S01E01-E04.WEB-GRP", season = 1, from = 1, to = 4),
            subtitle("Dobi.S01E02.FR", language = "FR"),
            subtitle("Dobi.S01E02.elsewhere", url = "https://example.com/x.zip"),
        )

        val search = subDl.searchById(episode, listOf("en", "de")) as SubtitleSearch.Found

        assertThat(search.matches.map { "${it.language}:${it.release}" }).containsExactly("en:Dobi.S01E02.WEB-GRP", "de:Dobi.S01E02.HDTV-OTHER")
        val first = search.matches.first()
        assertThat(first.hearingImpaired).isTrue()
        assertThat(first.hashMatch).isFalse()
        assertThat(first.provider).isEqualTo("subdl")
        assertThat(first.url).startsWith("https://dl.subdl.com/subtitle/")
        assertThat(first.feature).isEqualTo("Dobi S01E02")
        assertThat(transport.sent.single().url).contains("languages=DE,EN")
    }

    @Test
    fun `should tell a refused key from no subtitles`() {
        searchAnswer = HttpHelper.PageResponse(200, """{"status":false,"error":"can't find subtitle"}""")
        assertThat((subDl.searchById(episode, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()

        searchAnswer = HttpHelper.PageResponse(403, "")
        assertThat(subDl.searchById(episode, listOf("en"))).isEqualTo(SubtitleSearch.Refused(403))

        // nothing asked for a language SubDL doesn't have
        transport.sent.clear()
        assertThat((subDl.searchById(episode, listOf("xx")) as SubtitleSearch.Found).matches).isEmpty()
        assertThat(transport.sent).isEmpty()
    }

    @Test
    fun `should unpack the one subtitle of the archive, with the key only for SubDL`() {
        val file = subDl.fetch("https://dl.subdl.com/subtitle/1-2.zip") as Fetched.File

        assertThat(file.fileName).isEqualTo("Dobi.S01E02.WEB-GRP.srt")
        assertThat(String(file.bytes)).contains("Hi")
        assertThat(subDl.fetch("https://dl.subdl.com.example.com/subtitle/1-2.zip")).isInstanceOf(Fetched.Failed::class.java)
        assertThat(transport.fetched).containsExactly("https://dl.subdl.com/subtitle/1-2.zip")

        // two discs or a pack: which one is the video's isn't known
        fileAnswer = { HttpHelper.BinaryResponse(200, zip("CD1.srt" to "a", "CD2.srt" to "b")) }
        assertThat(subDl.fetch("https://dl.subdl.com/subtitle/1-3.zip")).isEqualTo(Fetched.Gone)
        fileAnswer = { HttpHelper.BinaryResponse(200, zip("readme.txt" to "x", "sub/Dobi.ass" to "[Script Info]")) }
        assertThat((subDl.fetch("https://dl.subdl.com/subtitle/1-4.zip") as Fetched.File).fileName).isEqualTo("Dobi.ass")
        fileAnswer = { HttpHelper.BinaryResponse(200, zip("readme.txt" to "x")) }
        assertThat(subDl.fetch("https://dl.subdl.com/subtitle/1-5.zip")).isEqualTo(Fetched.Gone)

        fileAnswer = { HttpHelper.BinaryResponse(403, ByteArray(0)) }
        assertThat(subDl.fetch("https://dl.subdl.com/subtitle/1-6.zip")).isInstanceOf(Fetched.LimitReached::class.java)
    }

    @Test
    fun `should send the key to the download host only`() {
        val headersSeen = mutableListOf<Map<String, String>>()
        val client = SubDlSubtitles("secret-key", object : ProviderTransport by transport {
            override fun bytes(url: String, headers: Map<String, String>): HttpHelper.BinaryResponse? {
                headersSeen += headers
                return transport.bytes(url, headers)
            }
        }, TestHosters.noRateLimit("subdl-test-headers"))

        client.fetch("https://dl.subdl.com/subtitle/1-2.zip")
        client.fetch("https://example.com/subtitle/1-2.zip")

        assertThat(headersSeen.single()["x-api-key"]).isEqualTo("secret-key")
    }
}

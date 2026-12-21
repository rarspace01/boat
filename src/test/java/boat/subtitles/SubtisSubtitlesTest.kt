package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SubtisSubtitlesTest {

    private fun found(id: Int, link: String = "https://api.subt.is/v1/subtitle/link/$id") = HttpHelper.PageResponse(200,
        """{"title":{"id":1,"slug":"kebi-2001","imdb_id":"42","type":"movie","year":2001,"title_name":"Kebi"},""" +
                """"release_group":{"id":3,"release_group_name":"GRP"},"subtitle_group":{"id":1,"website":"https://example.org","subtitle_group_name":"X"},""" +
                """"subtitle":{"id":$id,"bytes":3128761409,"is_valid":true,"rip_type":"WEBRip","resolution":"1080p","subtitle_link":"$link",""" +
                """"queried_times":12,"title_file_name":"Kebi.2001.1080p.WEBRip-GRP.mp4","subtitle_file_name":"Kebi.2001.1080p.WEBRip-GRP.srt"}}""")

    private val notFound = HttpHelper.PageResponse(404, "")

    private var answers: (String) -> HttpHelper.PageResponse = { found(7) }
    private val transport = FakeProviderTransport({ answers(it.url) }, { HttpHelper.BinaryResponse(200, "1\n00:00:01,000 --> 00:00:02,000\nHola\n".toByteArray()) })
    private val subtis = SubtisSubtitles(transport, TestHosters.noRateLimit("subtis-test"))

    @Test
    fun `should find a Spanish hash match by the hash`() {
        val search = subtis.searchByHash("8E245D9679D31E12", 3_128_761_409, listOf("en", "es")) as SubtitleSearch.Found

        assertThat(transport.sent.map { it.url }).containsExactly("https://api.subt.is/v1/subtitle/find/file/hash/8e245d9679d31e12")
        val match = search.matches.single()
        assertThat(match.hashMatch).isTrue()
        assertThat(match.language).isEqualTo("es")
        assertThat(match.provider).isEqualTo("subtis")
        assertThat(match.url).isEqualTo("https://api.subt.is/v1/subtitle/link/7")
        assertThat(match.release).isEqualTo("Kebi.2001.1080p.WEBRip-GRP")
        assertThat(match.feature).isEqualTo("Kebi (2001)")
    }

    @Test
    fun `should find a subtitle of a file of the same size without a hash match, to be synced`() {
        answers = { url -> if ("/hash/" in url) notFound else found(8) }

        val match = (subtis.searchByHash("abc", 3_128_761_409, listOf("es")) as SubtitleSearch.Found).matches.single()

        assertThat(transport.sent.map { it.url.substringAfter("/find/file/") }).containsExactly("hash/abc", "bytes/3128761409")
        assertThat(match.hashMatch).isFalse()
        assertThat(match.url).endsWith("/link/8")
    }

    @Test
    fun `should only ask for Spanish and only keep links of Subtis`() {
        assertThat((subtis.searchByHash("abc", 100, listOf("en", "de")) as SubtitleSearch.Found).matches).isEmpty()
        assertThat(transport.sent).isEmpty()

        answers = { found(9, link = "https://example.com/x.srt") }
        assertThat(subtis.searchByHash("abc", 100, listOf("es"))).isInstanceOf(SubtitleSearch.Failed::class.java)

        answers = { HttpHelper.PageResponse(429, "", 30) }
        assertThat(subtis.searchByHash("abc", 100, listOf("es"))).isEqualTo(SubtitleSearch.RateLimited(30))
    }

    @Test
    fun `should fetch only from Subtis`() {
        assertThat(String((subtis.fetch("https://api.subt.is/v1/subtitle/link/7") as Fetched.File).bytes)).contains("Hola")
        assertThat(subtis.fetch("https://example.com/v1/subtitle/link/7")).isInstanceOf(Fetched.Failed::class.java)
        assertThat(transport.fetched).hasSize(1)
    }
}

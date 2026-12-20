package boat.subtitles

import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class OpenSubtitlesTest {

    // shaped like an answer of /subtitles of the OpenSubtitles REST api, shortened
    private val answer = """{"total_pages":1,"total_count":3,"per_page":60,"page":1,"data":[
        {"id":"9000001","type":"subtitle","attributes":{"subtitle_id":"9000001","language":"en","download_count":1520,
         "hearing_impaired":false,"foreign_parts_only":false,"fps":23.976,"release":"Dobi.S01E02.1080p.WEB.h264-GRP",
         "moviehash_match":true,"feature_details":{"feature_type":"Episode","title":"Second","parent_title":"Dobi",
         "season_number":1,"episode_number":2},"files":[{"file_id":7000001,"cd_number":1,"file_name":"Dobi.S01E02.srt"}]}},
        {"id":"9000002","type":"subtitle","attributes":{"language":"DE","download_count":12,"hearing_impaired":true,
         "foreign_parts_only":true,"moviehash_match":true,"files":[{"file_id":7000002}]}},
        {"id":"9000003","type":"subtitle","attributes":{"language":"en","download_count":90,"moviehash_match":false,
         "release":"Dobi.S01E02.720p.HDTV-OTHER","files":[{"file_id":7000003}]}}
    ]}"""

    private val requests = mutableListOf<Pair<String, Map<String, String>>>()

    private fun client(key: String? = "key", response: HttpHelper.PageResponse) =
        OpenSubtitles({ key }) { url, headers -> requests += url to headers; response }

    @Test
    fun `should ask with the parameters sorted and only keep the hash matches`() {
        val search = client(response = HttpHelper.PageResponse(200, answer)).searchByHash("8E245D9679D31E12", listOf("en", "de", "en"))

        val (url, headers) = requests.single()
        assertThat(url).isEqualTo("https://api.opensubtitles.com/api/v1/subtitles?languages=de,en&moviehash=8e245d9679d31e12&moviehash_match=only")
        assertThat(headers).containsEntry("Api-Key", "key").containsEntry("User-Agent", "boat v1")
        assertThat((search as SubtitleSearch.Found).matches).containsExactly(
            SubtitleMatch("en", "Dobi.S01E02.1080p.WEB.h264-GRP", hearingImpaired = false, foreignPartsOnly = false, downloadCount = 1520,
                hashMatch = true, fileId = 7000001, feature = "Dobi S01E02"),
            SubtitleMatch("de", null, hearingImpaired = true, foreignPartsOnly = true, downloadCount = 12,
                hashMatch = true, fileId = 7000002, feature = null),
        )
    }

    @Test
    fun `should tell a refused key, a rate limit and a failure apart`() {
        assertThat(client(response = HttpHelper.PageResponse(429, "", retryAfterSeconds = 5)).searchByHash("1", listOf("en")))
            .isEqualTo(SubtitleSearch.RateLimited(5))
        assertThat(client(response = HttpHelper.PageResponse(401, "")).searchByHash("1", listOf("en"))).isEqualTo(SubtitleSearch.Refused(401))
        assertThat(client(response = HttpHelper.PageResponse(0, "")).searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(client(response = HttpHelper.PageResponse(503, "")).searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(client(response = HttpHelper.PageResponse(200, "<html>")).searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(client(response = HttpHelper.PageResponse(200, """{"data":[]}""")).searchByHash("1", listOf("en")))
            .isEqualTo(SubtitleSearch.Found(emptyList()))
    }

    @Test
    fun `should not ask without an api key`() {
        val openSubtitles = client(key = null, response = HttpHelper.PageResponse(200, answer))

        assertThat(openSubtitles.isConfigured).isFalse()
        assertThat(openSubtitles.searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Refused::class.java)
        assertThat(requests).isEmpty()
    }
}

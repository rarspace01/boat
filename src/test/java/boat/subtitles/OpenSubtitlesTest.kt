package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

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

    private var transport = FakeOpenSubtitlesTransport.inTurn(HttpHelper.PageResponse(200, answer))
    private val requests: List<Pair<String, Map<String, String>>> get() = transport.sent.map { it.url to it.headers }
    private val pauses = mutableListOf<Duration>()

    /** Answers with [responses] in turn, the last one again and again. */
    private fun client(
        key: String? = "key",
        vararg responses: HttpHelper.PageResponse,
        rateLimiter: RateLimiter = TestHosters.noRateLimit("opensubtitles-test"),
    ): OpenSubtitles {
        transport = FakeOpenSubtitlesTransport.inTurn(*responses)
        return FakeOpenSubtitlesTransport.client(transport, key, pauses = pauses, rateLimiter = rateLimiter)
    }

    private fun client(key: String? = "key", response: HttpHelper.PageResponse) = client(key, *arrayOf(response))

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
    fun `should search by id with the parameters sorted and keep the subtitles of every release`() {
        val search = client(response = HttpHelper.PageResponse(200, answer)).searchById(SubtitleQuery.EpisodeByImdb("tt0012345", 1, 2), listOf("en"))

        assertThat(requests.single().first)
            .isEqualTo("https://api.opensubtitles.com/api/v1/subtitles?episode_number=2&languages=en&parent_imdb_id=12345&season_number=1")
        assertThat((search as SubtitleSearch.Found).matches.map { it.fileId }).containsExactly(7000001L, 7000002L, 7000003L)
    }

    @Test
    fun `should tell whether an answer has all subtitles`() {
        assertThat(OpenSubtitles.isComplete("""{"total_count":3,"data":[]}""", 3)).isTrue()
        assertThat(OpenSubtitles.isComplete("""{"total_count":300,"data":[]}""", 50)).isFalse()
        assertThat(OpenSubtitles.isComplete("""{"data":[]}""", 0)).isTrue()
        val search = client(response = HttpHelper.PageResponse(200, """{"total_count":70,"data":[{"attributes":{"language":"en","files":[{"file_id":1}]}}]}"""))
            .searchByHashAndId("8e245d9679d31e12", SubtitleQuery.Movie(603), listOf("en"))
        assertThat((search as SubtitleSearch.Found).complete).isFalse()
    }

    @Test
    fun `should build the search by id of movies and episodes of TMDB`() {
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.Movie(603), listOf("de", "en")))
            .isEqualTo("https://api.opensubtitles.com/api/v1/subtitles?languages=de,en&tmdb_id=603")
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.EpisodeByTmdb(1399, 3, 9), listOf("en")))
            .isEqualTo("https://api.opensubtitles.com/api/v1/subtitles?episode_number=9&languages=en&parent_tmdb_id=1399&season_number=3")
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.Movie(603), listOf("en"), hash = "8E245D9679D31E12"))
            .isEqualTo("https://api.opensubtitles.com/api/v1/subtitles?languages=en&moviehash=8e245d9679d31e12&tmdb_id=603")
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.EpisodeByImdb("tt00", 1, 1), listOf("en"))).isNull()
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.EpisodeByImdb("nm123", 1, 1), listOf("en"))).isNull()
    }

    @Test
    fun `should tell a refused key, a rate limit and a failure apart`() {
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

    @Test
    fun `should try again after the pause OpenSubtitles asks for`() {
        val search = client("key", HttpHelper.PageResponse(429, "", retryAfterSeconds = 5), HttpHelper.PageResponse(429, ""),
            HttpHelper.PageResponse(200, answer)).searchByHash("1", listOf("en"))

        assertThat(search).isInstanceOf(SubtitleSearch.Found::class.java)
        assertThat(pauses).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(20))
    }

    @Test
    fun `should give up when OpenSubtitles keeps refusing`() {
        val search = client(response = HttpHelper.PageResponse(429, "", retryAfterSeconds = 5)).searchByHash("1", listOf("en"))

        assertThat(search).isEqualTo(SubtitleSearch.RateLimited(5))
        assertThat(requests).hasSize(1 + OpenSubtitles.MAX_RETRIES)
    }

    @Test
    fun `should not send more than 4 requests a second`() {
        val limiter = OpenSubtitles.defaultRateLimiter()
        assertThat(limiter.rateLimiterConfig.limitForPeriod).isEqualTo(1)
        assertThat(limiter.rateLimiterConfig.limitRefreshPeriod).isEqualTo(Duration.ofMillis(250))
        val openSubtitles = client("key", HttpHelper.PageResponse(200, answer), rateLimiter = limiter)

        val start = System.nanoTime()
        repeat(5) { openSubtitles.searchByHash("1", listOf("en")) }

        // the first one right away, the other four a quarter of a second apart
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(900))
    }

    @Test
    fun `should give up when its turn doesn't come`() {
        val busy = RateLimiter.of("busy", RateLimiterConfig.custom().limitForPeriod(1).limitRefreshPeriod(Duration.ofHours(1))
            .timeoutDuration(Duration.ZERO).build())
        val openSubtitles = client("key", HttpHelper.PageResponse(200, answer), rateLimiter = busy)

        assertThat(openSubtitles.searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Found::class.java)
        assertThat(openSubtitles.searchByHash("1", listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(requests).hasSize(1)
    }

    private val login = OpenSubtitlesLogin("token", "vip-api.opensubtitles.com", java.time.Instant.EPOCH, 1000, vip = true)

    @Test
    fun `should log in with the user and ask the host the login names`() {
        val openSubtitles = client("key", HttpHelper.PageResponse(200,
            """{"user":{"allowed_downloads":1000,"level":"VIP Member","user_id":1,"vip":true},"base_url":"vip-api.opensubtitles.com","token":"secret","status":200}"""))

        val result = openSubtitles.login()

        assertThat((result as LoginResult.LoggedIn).login.apiHost).isEqualTo("vip-api.opensubtitles.com")
        assertThat(result.login.token).isEqualTo("secret")
        assertThat(result.login.allowedDownloads).isEqualTo(1000)
        val sent = transport.sent.single()
        assertThat(sent.url).isEqualTo("https://api.opensubtitles.com/api/v1/login")
        assertThat(com.google.gson.JsonParser.parseString(sent.body).asJsonObject.get("username").asString).isEqualTo("user")
    }

    @Test
    fun `should send the session to no other host than OpenSubtitles`() {
        val elsewhere = OpenSubtitles.parseLogin("""{"base_url":"api.example.org","token":"secret"}""", java.time.Instant.EPOCH)
        assertThat(elsewhere?.apiHost).isEqualTo("api.opensubtitles.com")
        assertThat(OpenSubtitles.parseLogin("""{"base_url":"https://vip-api.opensubtitles.com/","token":"t"}""", java.time.Instant.EPOCH)?.apiHost)
            .isEqualTo("vip-api.opensubtitles.com")
        assertThat(OpenSubtitles.isOpenSubtitlesHost("evilopensubtitles.com")).isFalse()
        assertThat(OpenSubtitles.parseLink("""{"link":"https://example.org/x.srt"}""")).isNull()
        assertThat(OpenSubtitles.parseLink("""{"link":"http://www.opensubtitles.com/x.srt"}""")).isNull()
    }

    @Test
    fun `should not log in without user and password`() {
        val openSubtitles = FakeOpenSubtitlesTransport.client(transport, credentials = null)

        assertThat(openSubtitles.canDownload).isFalse()
        assertThat(openSubtitles.login()).isInstanceOf(LoginResult.Refused::class.java)
        assertThat(transport.sent).isEmpty()
    }

    @Test
    fun `should ask for a download with the session and fetch the file`() {
        val openSubtitles = client("key", HttpHelper.PageResponse(200, """{"link":"https://www.opensubtitles.com/download/abc/x.srt",
            "file_name":"Dobi.S01E02.srt","requests":3,"remaining":997,"message":"Your quota will be renewed in 07 hours",
            "reset_time":"07 hours and 30 minutes","reset_time_utc":"2026-12-21T13:03:16.000Z"}"""))

        val link = openSubtitles.downloadLink(7000001, login) as DownloadLink.Link

        assertThat(link).isEqualTo(DownloadLink.Link("https://www.opensubtitles.com/download/abc/x.srt", "Dobi.S01E02.srt", 997,
            java.time.Instant.parse("2026-12-21T13:03:16Z")))
        val sent = transport.sent.single()
        assertThat(sent.url).isEqualTo("https://vip-api.opensubtitles.com/api/v1/download")
        assertThat(sent.body).isEqualTo("""{"file_id":7000001}""")
        assertThat(sent.headers).containsEntry("Authorization", "Bearer token").containsEntry("Api-Key", "key")
        assertThat(openSubtitles.fetchFile(link)?.toString(Charsets.UTF_8)).contains("Hello")
    }

    @Test
    fun `should tell the daily limit, a lost session and a removed subtitle apart`() {
        assertThat(client("key", HttpHelper.PageResponse(406, "")).downloadLink(1, login)).isEqualTo(DownloadLink.LimitReached)
        assertThat(client("key", HttpHelper.PageResponse(401, "")).downloadLink(1, login)).isEqualTo(DownloadLink.LoggedOut)
        assertThat(client("key", HttpHelper.PageResponse(410, "")).downloadLink(1, login)).isEqualTo(DownloadLink.Gone(410))
        assertThat(client("key", HttpHelper.PageResponse(500, "")).downloadLink(1, login)).isInstanceOf(DownloadLink.Failed::class.java)
        assertThat(client("key", HttpHelper.PageResponse(200, "{}")).downloadLink(1, login)).isInstanceOf(DownloadLink.Failed::class.java)
    }
}

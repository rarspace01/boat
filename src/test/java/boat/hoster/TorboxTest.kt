package boat.hoster

import boat.core.HttpHelper
import boat.expectedErrors
import boat.search.SearchHit
import boat.transfer.TransferStatus
import io.github.resilience4j.ratelimiter.RateLimiter
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** The answers follow the shapes of the TorBox API docs (api-docs.torbox.app). */
internal class TorboxTest {

    private val httpHelper: HttpHelper = mockk()
    private val waits = mutableListOf<Duration>()
    private var now = Instant.parse("2026-01-02T12:30:00Z")
    private val torbox = Torbox(
        httpHelper, apiKey = { "secret-key" }, rateLimiter = RateLimiter.ofDefaults("torbox-test"), pause = { waits += it }, boundary = { "b" }, now = { now },
    )

    private val api = "https://api.torbox.app/v1/api/"

    private fun ok(json: String) = HttpHelper.PageResponse(200, json)

    private fun answerGet(endpoint: String, json: String, status: Int = 200) {
        every { httpHelper.getPageResponse(api + endpoint, any()) } returns HttpHelper.PageResponse(status, json)
    }

    private fun success(data: String) = """{"success":true,"error":null,"detail":"ok","data":$data}"""

    private val hashA = "123456789cef825718eda30637230585e3330599"
    private val hashB = "987654321cef825718eda30637230585e3330599"

    private val listAnswer = success(
        """[
        {"id":11,"hash":"$hashA","name":"ubuntu-16.04.2-live-server-amd64.iso","size":587400285,"download_state":"downloading",
         "progress":0.5,"download_speed":1048576,"eta":280,"download_finished":false,"download_present":false},
        {"id":12,"hash":"$hashB","name":"ubuntu-20.04.2-live-server-amd64.iso","size":256400192,"download_state":"cached",
         "progress":1,"download_speed":0,"eta":0,"download_finished":true,"download_present":true},
        {"name":"broken, no id"}]"""
    )

    @Test
    fun shouldSendTheApiKeyInTheHeaderNotInTheUrl() {
        val url = slot<String>()
        val headers = slot<Map<String, String>>()
        every { httpHelper.getPageResponse(capture(url), capture(headers)) } returns ok(listAnswer)

        expectedErrors(Torbox::class.java) { torbox.getTransfers() }

        assertThat(url.captured).isEqualTo(api + "torrents/mylist?bypass_cache=true&files=false").doesNotContain("secret-key")
        assertThat(headers.captured).containsEntry("Authorization", "Bearer secret-key")
    }

    @Test
    fun shouldReadTheTorrentsOfTheList() {
        answerGet("torrents/mylist?bypass_cache=true&files=false", listAnswer)

        var torrents = emptyList<HosterTransfer>()
        val errors = expectedErrors(Torbox::class.java) { torrents = torbox.getTransfers() }

        // the broken one is skipped, not all of them
        assertThat(errors.map { it.formattedMessage }).singleElement().asString().startsWith("couldn't parse torrent")
        assertThat(torrents).hasSize(2)
        val downloading = torrents[0]
        assertThat(downloading.source).isEqualTo("Torbox")
        assertThat(downloading.remoteId).isEqualTo("11")
        assertThat(downloading.remoteTransferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(downloading.remoteProgressInPercent).isEqualTo(0.5)
        assertThat(downloading.eta).isEqualTo(Duration.ofSeconds(280))
        assertThat(downloading.speedBytesPerSecond).isEqualTo(1048576)
        assertThat(downloading.infoHash).isEqualToIgnoringCase(hashA)
        val ready = torrents[1]
        assertThat(ready.remoteTransferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(ready.remoteProgressInPercent).isEqualTo(1.0)
    }

    @Test
    fun shouldKeepTheProgressBetween0And1() {
        answerGet(
            "torrents/mylist?bypass_cache=true&files=false",
            success("""[{"id":1,"name":"x","size":10,"download_state":"downloading","progress":1.2},
                        {"id":2,"name":"y","size":10,"download_state":"downloading","progress":0.25}]"""),
        )

        assertThat(torbox.getTransfers().map { it.remoteProgressInPercent }).containsExactly(1.0, 0.25)
    }

    @Test
    fun shouldListNothingForAnError() {
        answerGet("torrents/mylist?bypass_cache=true&files=false", """{"success":false,"error":"BAD_TOKEN","detail":"Invalid token","data":null}""", 401)

        val errors = expectedErrors(Torbox::class.java) { assertThat(torbox.getTransfers()).isEmpty() }

        assertThat(errors.map { it.formattedMessage }).singleElement().asString().contains("BAD_TOKEN")
    }

    @Test
    fun shouldLogARefusalThatComesWithoutAnAnswer() {
        // HttpHelper gives no page for a non-2xx status, so only the status tells what went wrong
        answerGet("torrents/mylist?bypass_cache=true&files=false", "", 401)

        val errors = expectedErrors(Torbox::class.java) { assertThat(torbox.getTransfers()).isEmpty() }

        assertThat(errors.map { it.formattedMessage }).singleElement().asString().contains("HTTP 401")
    }

    @Test
    fun shouldAddAMagnetAsMultipartForm() {
        val body = slot<String>()
        val headers = slot<Map<String, String>>()
        every { httpHelper.postPageResponse(api + "torrents/createtorrent", capture(body), capture(headers)) } returns
            ok(success("""{"hash":"$hashA","torrent_id":4711,"auth_id":"x"}"""))

        val result = torbox.addToDownloadQueue("magnet:?xt=urn:btih:$hashA&dn=x")

        assertThat(result.remoteId).isEqualTo("4711")
        // every answer has an "error" field, the message of a success mustn't look like an error
        assertThat(result.message).doesNotContain("error")
        assertThat(headers.captured).containsEntry("Content-Type", "multipart/form-data; boundary=b")
        assertThat(body.captured).isEqualTo(
            "--b\r\nContent-Disposition: form-data; name=\"magnet\"\r\n\r\nmagnet:?xt=urn:btih:$hashA&dn=x\r\n--b--\r\n"
        )
    }

    @Test
    fun shouldSayWhenTorboxOnlyQueuedTheMagnet() {
        every { httpHelper.postPageResponse(api + "torrents/createtorrent", any(), any()) } returns
            ok(success("""{"hash":"$hashA","queued_id":5,"auth_id":"x"}"""))

        val result = torbox.addToDownloadQueue("magnet:?xt=urn:btih:$hashA")

        assertThat(result.message).startsWith("queued").doesNotContain("error")
        assertThat(result.remoteId).isNull()
    }

    @Test
    fun shouldReportARefusedMagnetAsError() {
        every { httpHelper.postPageResponse(api + "torrents/createtorrent", any(), any()) } returns
            HttpHelper.PageResponse(429, """{"success":false,"error":"ACTIVE_LIMIT","detail":"max active","data":null}""")

        lateinit var result: AddTransferResult
        expectedErrors(Torbox::class.java) { result = torbox.addToDownloadQueue("magnet:?xt=urn:btih:$hashA") }

        assertThat(result.message).startsWith("error").contains("ACTIVE_LIMIT")
        assertThat(result.remoteId).isNull()
    }

    @Test
    fun shouldNotAddDirectDownloadUrls() {
        assertThat(torbox.addToDownloadQueue("https://example.org/file.mkv").message).startsWith("error")
        verify(exactly = 0) { httpHelper.postPageResponse(any(), any(), any()) }
    }

    @Test
    fun shouldTryARequestRefusedAsTooManyAgain() {
        every { httpHelper.getPageResponse(api + "user/me", any()) } returnsMany listOf(
            HttpHelper.PageResponse(429, "", retryAfterSeconds = 7),
            ok(success("""{"plan":2}""")),
        )
        answerStats("[]")

        assertThat(torbox.getRemainingTrafficInMB()).isEqualTo(dailyLimitInMB)
        assertThat(waits).containsExactly(Duration.ofSeconds(7))
    }

    private val dailyLimitInMB = 1.5 * 1024 * 1024

    private fun answerStats(hours: String) =
        answerGet("user/stats?general=false&bandwidth=true&bandwidth_grouping=hour", success("""{"bandwidth":$hours}"""))

    private fun hour(date: String, gib: Long) = """{"date":"$date","bytes_downloaded":${gib * 1024 * 1024 * 1024}}"""

    @Test
    fun shouldReportWhatIsLeftOfTheDailyBandwidth() {
        answerGet("user/me", success("""{"plan":1}"""))
        // the first is over 24 hours old, the second partly
        answerStats("[${hour("2026-01-01T11:00:00Z", 1000)},${hour("2026-01-01T12:00:00Z", 100)},${hour("2026-01-02T13:00:00+01:00", 36)}]")
        assertThat(torbox.getRemainingTrafficInMB()).isEqualTo(1400.0 * 1024)

        answerStats("[${hour("2026-01-02T12:00:00Z", 1800)}]")
        assertThat(torbox.getRemainingTrafficInMB()).isZero()
    }

    @Test
    fun shouldCountTheWholeLimitAsLeftWithoutReadableStatistics() {
        answerGet("user/me", success("""{"plan":1}"""))
        listOf("null", """[{"date":"yesterday","bytes_downloaded":1}]""", """[{"bytes_downloaded":1}]""").forEach {
            answerStats(it)
            assertThat(torbox.getRemainingTrafficInMB()).`as`(it).isEqualTo(dailyLimitInMB)
        }
    }

    @Test
    fun shouldHaveNoTrafficForAWhileAfterTheDailyLimit() {
        answerGet("user/me", success("""{"plan":1}"""))
        answerStats("[]")
        answerGet("torrents/mylist?bypass_cache=true&id=12", success("""{"id":12,"files":[{"id":0,"name":"a"}]}"""))
        val requestLink = api + "torrents/requestdl?token=secret-key&torrent_id=12&file_id=0&redirect=false"
        val gib = 1024L * 1024 * 1024
        every { httpHelper.getPageResponse(requestLink, any()) } returns HttpHelper.PageResponse(
            429, "",
            errorPage = """{"success":false,"error":"DAILY_BANDWIDTH_LIMIT_EXCEEDED","detail":"x",
                "data":{"daily_bandwidth_limit":${2048 * gib},"daily_bandwidth_usage":${2100 * gib}}}""",
        )

        expectedErrors(Torbox::class.java) {
            assertThat(torbox.getFiles(HosterTransfer("Torbox", name = "x", remoteId = "12"))).isEmpty()
        }

        // asking again in a few seconds is of no use
        assertThat(waits).isEmpty()
        verify(exactly = 1) { httpHelper.getPageResponse(requestLink, any()) }
        assertThat(torbox.getRemainingTrafficInMB()).isZero()

        now += Torbox.PAUSE_AFTER_DAILY_LIMIT
        assertThat(torbox.getRemainingTrafficInMB()).`as`("of the limit TorBox named").isEqualTo(2048.0 * 1024)
    }

    @Test
    fun shouldCountTheFreePlanAsWithoutTraffic() {
        answerGet("user/me", success("""{"plan":0}"""))

        assertThat(torbox.getRemainingTrafficInMB()).isZero()
        assertThat(torbox.getMaximumActiveTransfers()).isEqualTo(1)
    }

    @Test
    fun shouldTakeTheActiveLimitFromThePlanAndTheExtraSlots() {
        answerStats("[]")
        assertThat(torbox.getMaximumActiveTransfers()).`as`("before the plan is known").isEqualTo(3)
        mapOf(1 to 3, 3 to 5, 2 to 10).forEach { (plan, slots) ->
            answerGet("user/me", success("""{"plan":$plan}"""))
            torbox.getRemainingTrafficInMB()
            assertThat(torbox.getMaximumActiveTransfers()).`as`("plan $plan").isEqualTo(slots)
        }
        answerGet("user/me", success("""{"plan":3,"additional_concurrent_slots":2}"""))
        torbox.getRemainingTrafficInMB()
        assertThat(torbox.getMaximumActiveTransfers()).isEqualTo(7)
    }

    @Test
    fun shouldTakeTheSizeLimitFromThePlan() {
        answerStats("[]")
        val gib = 1024L * 1024 * 1024
        assertThat(torbox.getMaximumTorrentSizeInBytes()).`as`("before the plan is known").isEqualTo(200 * gib)
        mapOf(0 to 10 * gib, 1 to 200 * gib, 3 to 200 * gib, 2 to 1024 * gib).forEach { (plan, limit) ->
            answerGet("user/me", success("""{"plan":$plan}"""))
            torbox.getRemainingTrafficInMB()
            assertThat(torbox.getMaximumTorrentSizeInBytes()).`as`("plan $plan").isEqualTo(limit)
        }
    }

    @Test
    fun shouldFindTheCachedHitsByTheirHashes() {
        val cached = SearchHit(name = "a", magnetUri = "magnet:?xt=urn:btih:${hashA.uppercase()}&dn=a")
        val notCached = SearchHit(name = "b", magnetUri = "magnet:?xt=urn:btih:$hashB&dn=b")
        val withoutHash = SearchHit(name = "c", magnetUri = "")
        answerGet("torrents/checkcached?format=list&list_files=true&hash=$hashA,$hashB", success("""[{"name":"a","size":1,"hash":"$hashA"}]"""))

        assertThat(torbox.cachedTorrentIds(listOf(cached, notCached, withoutHash))).containsExactly(cached.torrentId)
    }

    @Test
    fun shouldReadTheCacheCheckAsObjectAndWithNothingCached() {
        val hit = SearchHit(name = "a", magnetUri = "magnet:?xt=urn:btih:$hashA&dn=a")
        answerGet("torrents/checkcached?format=list&list_files=true&hash=$hashA", success("""{"$hashA":{"name":"a","size":1,"hash":"$hashA"}}"""))
        assertThat(torbox.cachedTorrentIds(listOf(hit))).containsExactly(hit.torrentId)

        answerGet("torrents/checkcached?format=list&list_files=true&hash=$hashA", success("null"))
        assertThat(torbox.cachedTorrentIds(listOf(hit))).isEmpty()
    }

    @Test
    fun shouldTellTheFilesOfTheCachedHits() {
        val withFiles = SearchHit(name = "a", magnetUri = "magnet:?xt=urn:btih:$hashA&dn=a")
        val withoutFiles = SearchHit(name = "b", magnetUri = "magnet:?xt=urn:btih:$hashB&dn=b")
        answerGet(
            "torrents/checkcached?format=list&list_files=true&hash=$hashA,$hashB",
            success("""[{"name":"a","size":1,"hash":"$hashA","files":[{"name":"a/a.exe","size":1},{"short_name":"a.txt","size":1}]},
                {"name":"b","size":1,"hash":"$hashB","files":[]}]"""),
        )

        assertThat(torbox.cachedTorrentFiles(listOf(withFiles, withoutFiles)))
            .containsEntry(withFiles.torrentId, listOf("a/a.exe", "a.txt"))
            .containsEntry(withoutFiles.torrentId, null)
    }

    @Test
    fun shouldCheckTheCacheInBatches() {
        val hits = (1..150).map { SearchHit(name = "$it", magnetUri = "magnet:?xt=urn:btih:%040x".format(it)) }
        every { httpHelper.getPageResponse(match { it.startsWith(api + "torrents/checkcached") }, any()) } returns ok(success("[]"))

        assertThat(torbox.cachedTorrentIds(hits)).isEmpty()

        verify(exactly = 2) { httpHelper.getPageResponse(match { it.startsWith(api + "torrents/checkcached") }, any()) }
    }

    @Test
    fun shouldListTheFilesWithTheirDownloadLinks() {
        answerGet(
            "torrents/mylist?bypass_cache=true&id=12",
            success("""{"id":12,"name":"dir","files":[{"id":0,"name":"dir/a.mkv","short_name":"a.mkv","size":100},{"id":1,"name":"dir/b.srt","size":2}]}"""),
        )
        answerGet("torrents/requestdl?token=secret-key&torrent_id=12&file_id=0&redirect=false", success("\"https://cdn.example.org/a\""))
        answerGet("torrents/requestdl?token=secret-key&torrent_id=12&file_id=1&redirect=false", success("\"https://cdn.example.org/b\""))

        val files = torbox.getFiles(HosterTransfer("Torbox", name = "dir", remoteId = "12"))

        assertThat(files.map { it.name }).containsExactly("dir/a.mkv", "dir/b.srt")
        assertThat(files.map { it.url }).containsExactly("https://cdn.example.org/a", "https://cdn.example.org/b")
        assertThat(files[0].filesize).isEqualTo(100)
    }

    @Test
    fun shouldListNoFilesIfOneHasNoLink() {
        answerGet("torrents/mylist?bypass_cache=true&id=12", success("""{"id":12,"files":[{"id":0,"name":"a"},{"id":1,"name":"b"}]}"""))
        answerGet("torrents/requestdl?token=secret-key&torrent_id=12&file_id=0&redirect=false", success("\"https://cdn.example.org/a\""))
        answerGet("torrents/requestdl?token=secret-key&torrent_id=12&file_id=1&redirect=false", """{"success":false,"error":"DATABASE_ERROR","detail":"x","data":null}""", 500)

        expectedErrors(Torbox::class.java) {
            assertThat(torbox.getFiles(HosterTransfer("Torbox", name = "x", remoteId = "12"))).isEmpty()
        }
    }

    @Test
    fun shouldDeleteByTorrentId() {
        val body = slot<String>()
        every { httpHelper.postPageResponse(api + "torrents/controltorrent", capture(body), any()) } returns ok(success("null"))

        torbox.delete(HosterTransfer("Torbox", remoteId = "12"))

        assertThat(body.captured).isEqualTo("""{"torrent_id":12,"operation":"delete"}""")
    }
}

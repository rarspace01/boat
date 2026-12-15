package boat.hoster

import boat.core.HttpHelper
import boat.expectedErrors
import boat.search.SearchHit
import io.github.resilience4j.ratelimiter.RateLimiter
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/** AllDebrid has no cache check, a magnet it has is `ready` right after the upload. */
internal class AlldebridCacheProbeTest {

    private val httpHelper: HttpHelper = mockk()
    private val pauses = mutableListOf<Duration>()
    private val background = mutableListOf<() -> Unit>()
    private val alldebrid = Alldebrid(
        httpHelper, apiKey = { "key" }, maxCacheProbes = 3,
        rateLimiter = RateLimiter.ofDefaults("alldebrid-test"), pause = { pauses += it }, inBackground = { background += it },
    )

    private fun hash(n: Int) = n.toString().padStart(40, 'a')
    private fun hit(n: Int, rating: Double) = SearchHit(name = "Some.Release.$n", magnetUri = "magnet:?xt=urn:btih:${hash(n).uppercase()}&dn=x", searchRating = rating)
    private fun url(endpoint: String) = "https://api.alldebrid.com/$endpoint"
    private fun ok(json: String) = HttpHelper.PageResponse(200, json)

    private fun user(json: String) {
        every { httpHelper.postPageResponse(url("v4/user"), any(), any()) } returns ok("""{"status":"success","data":{"user":$json}}""")
    }

    init {
        user("""{"isPremium":true,"isTrial":false}""")
    }

    private fun accountHolds(vararg magnets: Pair<Int, Int>) {
        val list = magnets.joinToString(",") { (n, statusCode) -> """{"id":${900 + n},"filename":"held","hash":"${hash(n)}","size":1,"statusCode":$statusCode}""" }
        every { httpHelper.postPageResponse(url("v4.1/magnet/status"), any(), any()) } returns ok("""{"status":"success","data":{"magnets":[$list]}}""")
    }

    /** The upload answers the magnets in [ready] as ready, the others as downloading. */
    private fun uploadAnswers(vararg ready: Int, uploaded: MutableList<String> = mutableListOf()) {
        val body = slot<String>()
        every { httpHelper.postPageResponse(url("v4/magnet/upload"), capture(body), any()) } answers {
            uploaded += body.captured
            val hashes = Regex("btih%3A([0-9a-fA-F]{40})").findAll(body.captured).map { it.groupValues[1].lowercase() }.toList()
            val magnets = hashes.joinToString(",") { h ->
                val n = h.trimStart('a').toInt()
                """{"magnet":"magnet:?xt=urn:btih:$h","hash":"$h","name":"x","size":1,"id":$n,"ready":${n in ready}}"""
            }
            ok("""{"status":"success","data":{"magnets":[$magnets]}}""")
        }
        every { httpHelper.postPageResponse(url("v4/magnet/delete"), any(), any()) } returns ok("""{"status":"success","data":{"message":"deleted"}}""")
    }

    @Test
    fun shouldUploadTheBestRatedHitsAtOnceAndDeleteThemAgain() {
        accountHolds()
        val uploaded = mutableListOf<String>()
        uploadAnswers(2, 4, uploaded = uploaded)
        val hits = listOf(hit(1, 1.0), hit(2, 5.0), hit(3, 4.0), hit(4, 3.0), hit(5, 2.0))

        val cached = alldebrid.cachedTorrentIds(hits)

        assertThat(cached).containsExactlyInAnyOrder(hash(2), hash(4))
        // one upload with the three best rated, the hash in lower case
        assertThat(uploaded).singleElement().isEqualTo(
            listOf(2, 3, 4).joinToString("&") { "magnets%5B%5D=magnet%3A%3Fxt%3Durn%3Abtih%3A${hash(it)}" }
        )
        // the search doesn't wait for the deletes
        verify(exactly = 0) { httpHelper.postPageResponse(url("v4/magnet/delete"), any(), any()) }
        background.single()()
        // cached or not, nothing of the check stays in the account
        listOf(2, 3, 4).forEach { verify { httpHelper.postPageResponse(url("v4/magnet/delete"), "id=$it", any()) } }
        verify(exactly = 3) { httpHelper.postPageResponse(url("v4/magnet/delete"), any(), any()) }
    }

    @Test
    fun shouldKeepAProbeThatIsAddedBeforeItsDelete() {
        accountHolds()
        uploadAnswers(2)
        alldebrid.cachedTorrentIds(listOf(hit(1, 2.0), hit(2, 1.0)))

        // the queue picks the cached one right after the search, AllDebrid answers with the id of the probe
        assertThat(alldebrid.addToDownloadQueue(hit(2, 1.0).magnetUri).remoteId).isEqualTo("2")
        background.single()()

        verify(exactly = 1) { httpHelper.postPageResponse(url("v4/magnet/delete"), "id=1", any()) }
        verify(exactly = 0) { httpHelper.postPageResponse(url("v4/magnet/delete"), "id=2", any()) }
    }

    @Test
    fun shouldListNoProbeAsTransferUntilItIsDeleted() {
        accountHolds()
        uploadAnswers()
        alldebrid.cachedTorrentIds(listOf(hit(1, 2.0), hit(2, 1.0)))
        alldebrid.addToDownloadQueue(hit(2, 1.0).magnetUri)
        // AllDebrid lists both uploads and one magnet of the user
        every { httpHelper.postPageResponse(url("v4.1/magnet/status"), any(), any()) } returns ok(
            """{"status":"success","data":{"magnets":[""" +
                listOf(1, 2, 7).joinToString(",") { """{"id":$it,"filename":"m$it","hash":"${hash(it)}","size":1,"statusCode":1}""" } + "]}}"
        )

        // the probe 1 isn't the sync's business, the added 2 is
        assertThat(alldebrid.getTransfers().map { it.remoteId }).containsExactly("2", "7")

        // a probe whose delete failed is left like any magnet boat didn't add
        every { httpHelper.postPageResponse(url("v4/magnet/delete"), any(), any()) } returns HttpHelper.PageResponse(500, "")
        expectedErrors(Alldebrid::class.java) { background.single()() }
        assertThat(alldebrid.getTransfers().map { it.remoteId }).containsExactly("1", "2", "7")
    }

    @Test
    fun shouldNeitherUploadNorDeleteAMagnetTheAccountHolds() {
        // 1 is ready, 2 downloads
        accountHolds(1 to 4, 2 to 1)
        val uploaded = mutableListOf<String>()
        uploadAnswers(3, uploaded = uploaded)

        val cached = alldebrid.cachedTorrentIds(listOf(hit(1, 3.0), hit(2, 2.0), hit(3, 1.0)))

        assertThat(cached).containsExactlyInAnyOrder(hash(1), hash(3))
        assertThat(uploaded).singleElement().asString().contains(hash(3)).doesNotContain(hash(1)).doesNotContain(hash(2))
        background.forEach { it() }
        verify(exactly = 1) { httpHelper.postPageResponse(url("v4/magnet/delete"), "id=3", any()) }
        verify(exactly = 1) { httpHelper.postPageResponse(url("v4/magnet/delete"), any(), any()) }
    }

    @Test
    fun shouldUploadOnlyAsManyAsThereAreFreeActiveMagnets() {
        // 29 of 30 download, ready and failed ones don't count
        accountHolds(*((10..38).map { it to 1 } + listOf(40 to 4, 41 to 7)).toTypedArray())
        val uploaded = mutableListOf<String>()
        uploadAnswers(uploaded = uploaded)

        alldebrid.cachedTorrentIds(listOf(hit(1, 3.0), hit(2, 2.0), hit(3, 1.0)))

        assertThat(uploaded).singleElement().asString().contains(hash(1)).doesNotContain(hash(2)).doesNotContain(hash(3))
    }

    @Test
    fun shouldUploadAsManyAsTheAccountHasActiveMagnetsByDefault() {
        val unlimited = Alldebrid(httpHelper, apiKey = { "key" }, rateLimiter = RateLimiter.ofDefaults("alldebrid-test"), pause = {}, inBackground = {})
        accountHolds()
        val uploaded = mutableListOf<String>()
        uploadAnswers(uploaded = uploaded)

        unlimited.cachedTorrentIds((1..35).map { hit(it, it.toDouble()) })

        assertThat(uploaded.single().split("&")).hasSize(30)
        // the worst rated are left out
        assertThat(uploaded.single()).doesNotContain(hash(5)).contains(hash(6)).contains(hash(35))
    }

    @Test
    fun shouldCheckNothingWithoutASubscription() {
        user("""{"isPremium":false,"isTrial":false,"premiumUntil":0}""")

        assertThat(alldebrid.cachedTorrentIds(listOf(hit(1, 1.0)))).isEmpty()

        verify(exactly = 0) { httpHelper.postPageResponse(url("v4.1/magnet/status"), any(), any()) }
        verify(exactly = 0) { httpHelper.postPageResponse(url("v4/magnet/upload"), any(), any()) }
    }

    @Test
    fun shouldCheckNothingWhenTheTrialIsUsedUp() {
        user("""{"isPremium":true,"isTrial":true,"remainingTrialQuota":0}""")

        assertThat(alldebrid.cachedTorrentIds(listOf(hit(1, 1.0)))).isEmpty()

        verify(exactly = 0) { httpHelper.postPageResponse(url("v4/magnet/upload"), any(), any()) }
    }

    @Test
    fun shouldAskForTheTrafficOnlyOnceForSearchesInARow() {
        accountHolds()
        uploadAnswers()

        alldebrid.cachedTorrentIds(listOf(hit(1, 1.0)))
        alldebrid.cachedTorrentIds(listOf(hit(2, 1.0)))

        verify(exactly = 1) { httpHelper.postPageResponse(url("v4/user"), any(), any()) }
        verify(exactly = 2) { httpHelper.postPageResponse(url("v4/magnet/upload"), any(), any()) }
    }

    @Test
    fun shouldUploadNothingWithoutTheListOfTheAccount() {
        every { httpHelper.postPageResponse(url("v4.1/magnet/status"), any(), any()) } returns HttpHelper.PageResponse(500, "")

        assertThat(alldebrid.cachedTorrentIds(listOf(hit(1, 1.0)))).isEmpty()

        verify(exactly = 0) { httpHelper.postPageResponse(url("v4/magnet/upload"), any(), any()) }
    }

    @Test
    fun shouldAskNothingForHitsWithoutAnInfoHash() {
        assertThat(alldebrid.cachedTorrentIds(listOf(SearchHit(name = "direct", magnetUri = "https://example.test/file.mkv")))).isEmpty()

        verify(exactly = 0) { httpHelper.postPageResponse(any(), any(), any()) }
    }

    @Test
    fun shouldTryARefusedRequestAgainAfterAGrowingPause() {
        every { httpHelper.postPageResponse(url("v4/user"), any(), any()) } returnsMany listOf(
            HttpHelper.PageResponse(429, ""),
            HttpHelper.PageResponse(503, ""),
            ok("""{"status":"success","data":{"user":{"isPremium":true,"isTrial":false}}}"""),
        )

        assertThat(alldebrid.getRemainingTrafficInMB()).isEqualTo(Alldebrid.UNLIMITED_TRAFFIC_MB)

        assertThat(pauses).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2))
    }

    @Test
    fun shouldWaitAsLongAsAllDebridSaysAndGiveUpAfterThreeRetries() {
        every { httpHelper.postPageResponse(url("v4/user"), any(), any()) } returns HttpHelper.PageResponse(429, "", retryAfterSeconds = 5)

        assertThat(alldebrid.getRemainingTrafficInMB()).isEqualTo(0.0)

        assertThat(pauses).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5))
        verify(exactly = 4) { httpHelper.postPageResponse(url("v4/user"), any(), any()) }
    }

    @Test
    fun shouldSendTheRequestsInTurns() {
        val limiter = RateLimiter.of(
            "alldebrid-slow",
            io.github.resilience4j.ratelimiter.RateLimiterConfig.custom()
                .limitForPeriod(1).limitRefreshPeriod(Duration.ofHours(1)).timeoutDuration(Duration.ZERO).build()
        )
        val limited = Alldebrid(httpHelper, apiKey = { "key" }, rateLimiter = limiter, pause = {})
        every { httpHelper.postPageResponse(url("v4/user"), any(), any()) } returns ok("""{"status":"success","data":{"user":{"isPremium":true}}}""")

        assertThat(limited.getRemainingTrafficInMB()).isEqualTo(Alldebrid.UNLIMITED_TRAFFIC_MB)
        // no turn left: not sent
        assertThat(limited.getRemainingTrafficInMB()).isEqualTo(0.0)

        verify(exactly = 1) { httpHelper.postPageResponse(any(), any(), any()) }
    }
}

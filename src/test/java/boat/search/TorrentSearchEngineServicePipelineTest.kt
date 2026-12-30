package boat.search

import boat.expectedErrors
import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TorrentSearchEngineServicePipelineTest {

    private val cacheStateLookup: CacheStateLookup = mockk()
    private val torrentInfoService: TorrentInfoService = mockk()

    private fun hash(index: Int) = String.format("%040x", index.toLong() + 1)

    private fun torrent(index: Int, name: String = "Daca.2021.$index.1080p.BluRay.x264", seeders: Int = 10, sizeInMB: Double = 4000.0) =
        SearchHit("E", name = name, magnetUri = "magnet:?xt=urn:btih:" + hash(index), seeder = seeders, leecher = 1, sizeInMB = sizeInMB, size = "4 GB")

    private fun engine(results: () -> List<SearchHit>) = object : TorrentSearchEngine {
        override fun searchTorrents(searchName: String): List<SearchHit> = results()
        override fun getBaseUrl(): String = "http://engine.test"
    }

    private fun service(vararg engines: TorrentSearchEngine): TorrentSearchEngineService {
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg() }
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers { firstArg() }
        every { cacheStateLookup.canTakeCached(any()) } returns true
        val service = TorrentSearchEngineService(HttpHelper(), cacheStateLookup, torrentInfoService, engines.toList())
        return service
    }

    @Test
    fun shouldNotWaitForAnEngineWhichMissesTheDeadline() {
        val release = java.util.concurrent.CountDownLatch(1)
        val service = service(engine { listOf(torrent(1)) }, engine { release.await(); listOf(torrent(2)) })
        service.engineDeadline = java.time.Duration.ofMillis(300)

        val results = service.searchTorrents("Daca 2021")
        release.countDown()

        assertThat(results).containsExactly(torrent(1))
    }

    @Test
    fun shouldNotCutTheReleasesOfTheSearchedSeason() {
        val episodes = (1..150).map { torrent(it).copy(name = "Dobi S02E%02d 1080p".format(it)) }
        val pack = torrent(200).copy(name = "Dobi S02 1080p x265")
        val service = service(engine { emptyList() })

        assertThat(service.cutToTheBest(episodes + pack, "Dobi S02")).hasSize(100).contains(pack)
        assertThat(service.cutToTheBest(episodes + pack, "Dobi S02E150")).hasSize(100).contains(episodes[149])
        assertThat(service.cutToTheBest(episodes + pack, "Dobi")).hasSize(100).doesNotContain(pack)
    }

    @Test
    fun shouldReturnAtMost100ResultsAndCutOnlyAfterRatingAndSorting() {
        // 300 torrents with different seeders and sizes
        val torrents = (1..300).map { torrent(it, seeders = (it * 7) % 61 + 1, sizeInMB = 700.0 + (it * 13) % 9000) }
        val service = service(engine { torrents })

        val results = service.searchTorrents("Daca 2021")

        assertThat(results).hasSize(TorrentSearchEngineService.MAX_SEARCH_RESULTS)
        // sorted by the final rating, and what was cut has a rating which is not better than anything that is shown
        assertThat(results.map { it.searchRating }).isSortedAccordingTo(Comparator.reverseOrder())
        val cut = torrents.filter { it !in results }
        assertThat(cut).hasSize(200)
        assertThat(cut.maxOf { TorrentRating.evaluateRating(it, "Daca 2021").searchRating }).isLessThanOrEqualTo(results.last().searchRating)
    }

    @Test
    fun shouldFindASmallReleaseBehindManyLargerOnesIfOnlyThatIsWanted() {
        val large = (1..150).map { torrent(it, seeders = 50, sizeInMB = 9000.0) }
        val small = torrent(200, name = "Daca.2021.1080p.WEB.x265", seeders = 1, sizeInMB = 2000.0)
        val service = service(engine { large + small })

        val found = service.searchOnly("Daca 2021", null, 2021) { it.sizeInMB < 3000 }

        assertThat(found.couldSearch).isTrue
        assertThat(found.torrents.map { it.name }).containsExactly(small.name)
    }

    @Test
    fun shouldAskForTheCacheAndTrackerStatsOfEverythingBeforeTheCut() {
        val torrents = (1..250).map { torrent(it) }
        val service = service(engine { torrents })
        val checked = slot<List<SearchHit>>()
        every { cacheStateLookup.getCachedStateOfTorrents(capture(checked)) } answers { firstArg() }

        service.searchTorrents("Daca 2021")

        assertThat(checked.captured).hasSize(250)
    }

    @Test
    fun shouldDropBadQualityExplicitAndEmptyTorrentsBeforeTheLookups() {
        val good = torrent(1)
        val cam = torrent(2, name = "Daca.2021.HDCAM.x264")
        val noMagnet = torrent(3).copy(magnetUri = "")
        val noSize = torrent(4, sizeInMB = 0.0)
        val explicit = torrent(5, name = "Daca.2021.porn.1080p")
        val checked = slot<List<SearchHit>>()
        val service = service(engine { listOf(good, cam, noMagnet, noSize, explicit) })
        every { cacheStateLookup.getCachedStateOfTorrents(capture(checked)) } answers { firstArg() }

        val results = service.searchTorrents("Daca 2021")

        assertThat(checked.captured).containsExactly(good)
        assertThat(results).containsExactly(good)
    }

    @Test
    fun shouldTellACamTagFromTheTitleByTheSearch() {
        val cam = torrent(1, name = "Daca CAM")
        val title = torrent(2, name = "Daca Cam 2021 1080p")
        val service = service(engine { listOf(cam, title) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers { firstArg() }

        assertThat(service.searchTorrents("Daca 2021")).isEmpty()
        assertThat(service.searchTorrents("Daca Cam 2021").map { it.name }).contains(title.name)
    }

    @Test
    fun shouldKeepAScreenerBehindTheRealRelease() {
        val screener = torrent(1, name = "Daca.2021.1080p.DVDSCR.x264", seeders = 50)
        val real = torrent(2, name = "Daca.2021.1080p.BluRay.x264", seeders = 5)
        val service = service(engine { listOf(screener, real) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers { firstArg() }

        val results = service.searchTorrents("Daca 2021")

        assertThat(results.map { it.name }).containsExactly(real.name, screener.name)
    }

    @Test
    fun shouldDropTorrentsWithoutSeedersAtTheEndButKeepCachedOnes() {
        val dead = torrent(1, seeders = 0)
        val alive = torrent(2, seeders = 5)
        val cachedWithoutSeeders = torrent(3, seeders = 0).copy(cached = listOf("Premiumize"))
        val service = service(engine { listOf(dead, alive, cachedWithoutSeeders) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers { firstArg() }

        val results = service.searchTorrents("Daca 2021")

        assertThat(results).containsExactlyInAnyOrder(alive, cachedWithoutSeeders)
    }

    @Test
    fun shouldKeepTheBetterRatedOfDuplicatesFromSeveralEngines() {
        val weak = torrent(1, name = "Daca.2021.1080p").copy(searchRating = 1.0)
        val strong = torrent(1, name = "Daca.2021.1080p.BluRay.x264").copy(searchRating = 9.0)

        assertThat(TorrentSearchEngineService(HttpHelper(), cacheStateLookup, torrentInfoService, emptyList())
            .cleanDuplicates(listOf(weak, strong))).containsExactly(strong)
    }

    @Test
    fun shouldSurviveAnEngineWhichFails() {
        val service = service(engine { throw IllegalStateException("down") }, engine { listOf(torrent(1)) })

        val errors = expectedErrors(TorrentSearchEngineService::class.java) {
            assertThat(service.searchTorrents("Daca 2021")).hasSize(1)
        }

        assertThat(errors.map { it.formattedMessage }).singleElement().asString().contains("failed for [Daca 2021]")
    }

    @Test
    fun shouldSearchInOnePoolWhichAlsoRunsTheParallelStreamsOfTheEngines() {
        val pools = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.ForkJoinPool?>()
        // like the engines which fetch the pages of their torrents with a parallel stream
        val parallelEngine = engine {
            (1..20).toList().parallelStream().forEach { pools.add(java.util.concurrent.ForkJoinTask.getPool()) }
            listOf(torrent(1))
        }
        val service = service(parallelEngine, engine { listOf(torrent(2)) })

        service.searchTorrents("Daca 2021")
        service.searchTorrents("Daca 2021")

        assertThat(pools).hasSize(40)
        assertThat(pools.toSet()).hasSize(1)
        assertThat(pools.first()).isNotSameAs(java.util.concurrent.ForkJoinPool.commonPool())
        assertThat(pools.first()!!.parallelism).isEqualTo(boat.core.Workers.SEARCHES)
    }

    @Test
    fun shouldKeepTheResponseTimesOfTheActiveEnginesOnly() {
        val service = service(engine { listOf(SearchHit("test")) }, engine { emptyList() })
        assertThat(service.responseTimes).isNull()

        service.refreshTorrentSearchEngines()

        assertThat(service.responseTimes!!.engines).hasSize(1)
    }

    private fun engine(available: Boolean, results: () -> List<SearchHit>) = object : TorrentSearchEngine {
        override fun searchTorrents(searchName: String): List<SearchHit> = results()
        override fun isAvailable(): Boolean = available
        override fun getBaseUrl(): String = "http://engine.test"
    }

    @Test
    fun shouldTellThatNothingCouldBeSearchedIfNoEngineAnswers() {
        val service = service(engine(available = false) { emptyList() }, engine(available = false) { emptyList() })

        val result = service.search("Daca 2021")

        assertThat(result.couldSearch).isFalse
        assertThat(result.torrents).isEmpty()
    }

    @Test
    fun shouldTellThatNothingWasFoundIfAnEngineAnswers() {
        val service = service(engine(available = false) { emptyList() }, engine(available = true) { emptyList() })

        val result = service.search("Daca 2021")

        assertThat(result.couldSearch).isTrue
        assertThat(result.torrents).isEmpty()
    }

    @Test
    fun shouldNotCheckTheEnginesIfSomethingWasFound() {
        var checked = false
        val service = service(object : TorrentSearchEngine {
            override fun searchTorrents(searchName: String): List<SearchHit> = listOf(torrent(1))
            override fun isAvailable(): Boolean = true.also { checked = true }
            override fun getBaseUrl(): String = "http://engine.test"
        })

        val result = service.search("Daca 2021")

        assertThat(result.couldSearch).isTrue
        assertThat(result.torrents).containsExactly(torrent(1))
        assertThat(checked).isFalse
    }

    @Test
    fun shouldAskTheHostersAndTheTrackerAtTheSameTime() {
        val service = service(engine { listOf(torrent(1)) })
        // each waits for the other to have started, one after the other they would wait forever
        val cacheCheckStarted = java.util.concurrent.CountDownLatch(1)
        val statsStarted = java.util.concurrent.CountDownLatch(1)
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers {
            cacheCheckStarted.countDown()
            assertThat(statsStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue
            firstArg()
        }
        every { torrentInfoService.refreshTorrentStats(any()) } answers {
            statsStarted.countDown()
            assertThat(cacheCheckStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue
            firstArg()
        }

        assertThat(service.searchTorrents("Daca 2021")).containsExactly(torrent(1))
    }

    @Test
    fun shouldKeepBothTheCacheStateAndTheTrackerStats() {
        val cachedWithoutSeeders = torrent(1, seeders = 0)
        val service = service(engine { listOf(cachedWithoutSeeders, torrent(2, seeders = 0)) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers {
            firstArg<List<SearchHit>>().map { if (it == cachedWithoutSeeders) it.copy(cached = listOf("Premiumize")) else it }
        }
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg<List<SearchHit>>().map { it.copy(seeder = 3, statsVerified = true) } }

        val results = service.searchTorrents("Daca 2021")

        assertThat(results).hasSize(2)
        assertThat(results).allMatch { it.seeder == 3 && it.statsVerified }
        assertThat(results.single { it == cachedWithoutSeeders }.cached).containsExactly("Premiumize")
        // the cached one first
        assertThat(results.first()).isEqualTo(cachedWithoutSeeders)
    }

    @Test
    fun shouldLeaveOutACacheStateWhichDoesNotMatchTheTorrents() {
        val service = service(engine { listOf(torrent(1), torrent(2)) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers {
            listOf(firstArg<List<SearchHit>>().first().copy(cached = listOf("Premiumize")))
        }

        val results = service.searchTorrents("Daca 2021")

        assertThat(results).containsExactlyInAnyOrder(torrent(1), torrent(2)).allMatch { it.cached.isEmpty() }
    }

    @Test
    fun shouldSearchOnIfAHosterCantTellItsCache() {
        val alive = torrent(1, seeders = 5)
        val service = service(engine { listOf(alive) })
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } throws com.google.gson.JsonSyntaxException("not json")

        assertThat(service.searchTorrents("Daca 2021")).containsExactly(alive)
    }
}

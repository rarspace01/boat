package boat.search

import boat.download.MultifileHosterService
import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions
import org.junit.jupiter.api.Test

internal class TorrentSearchEngineServiceTest {
    private val torrentInfoService: TorrentInfoService = mockk()
    private val multifileHosterService: MultifileHosterService = mockk()

    @Test
    fun cleanDuplicates() {
        // Given
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        val s1 = SearchHit("S1", magnetUri = "btih:ABC&", searchRating = 1.0)
        val s2 = SearchHit("S2", magnetUri = "btih:ABC&", searchRating = 2.0)
        // When
        val torrentList = tse.cleanDuplicates(listOf(s1, s2))
        // Then
        Assertions.assertThat(torrentList[0]).isEqualTo(s2)
        Assertions.assertThat(torrentList.size).isEqualTo(1)
    }

    private fun torrent(name: String, seeder: Int, leecher: Int, cachedAt: String? = null) = SearchHit(
        name,
        seeder = seeder,
        leecher = leecher,
        size = "1.5 GB",
        magnetUri = "magnet:?xt=urn:btih:" + String.format("%040x", name.hashCode().toLong() and 0xffffffffL),
        cached = listOfNotNull(cachedAt),
    )

    /** The tracker knows nothing about the torrents, they are returned as they are. */
    private fun trackerWithoutStats() {
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg() }
    }

    @Test
    fun cachedTorrentsKeepTheirResultAndTheirRealSeeders() {
        trackerWithoutStats()
        every { multifileHosterService.canTakeCached(any()) } returns true
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        val noStats = torrent("Daca.2021.1080p", -1, -1, "Premiumize")
        val noSeeders = torrent("Daca.2021.2160p", 0, 3, "Premiumize")
        val reported = torrent("Daca.2021.720p", 40, 5, "Premiumize")

        val results = tse.rateResults(listOf(noStats, noSeeders, reported), "Daca 2021")

        Assertions.assertThat(results).containsExactlyInAnyOrder(noStats, noSeeders, reported)
        // no made up seeders, a hoster without the cache needs the real numbers
        Assertions.assertThat(results.associate { it.source to it.seeder })
            .containsExactlyInAnyOrderEntriesOf(mapOf("Daca.2021.1080p" to -1, "Daca.2021.2160p" to 0, "Daca.2021.720p" to 40))
    }

    @Test
    fun aCachedTorrentIsOnlyRatedAsInstantIfItsHosterCanTakeIt() {
        trackerWithoutStats()
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        val cachedWithoutSeeders = SearchHit(name = "Daca.2021.1080p.BluRay", sizeInMB = 8000.0, seeder = 0, leecher = 0, magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40), cached = listOf("Premiumize"))
        val alive = SearchHit(name = "Daca.2021.1080p.WEB", sizeInMB = 8000.0, seeder = 50, leecher = 2, magnetUri = "magnet:?xt=urn:btih:" + "b".repeat(40))

        every { multifileHosterService.canTakeCached(any()) } returns true
        Assertions.assertThat(tse.rateResults(listOf(alive, cachedWithoutSeeders), "Daca 2021").first()).isEqualTo(cachedWithoutSeeders)

        every { multifileHosterService.canTakeCached(any()) } returns false
        val rated = tse.rateResults(listOf(alive, cachedWithoutSeeders), "Daca 2021")
        Assertions.assertThat(rated.last().searchRating).isGreaterThan(rated.first().searchRating)
        // rated lower, but cached torrents stay on top of the list
        Assertions.assertThat(rated).containsExactly(cachedWithoutSeeders, alive)
    }

    @Test
    fun uncachedTorrentsWithoutSeedersAreDropped() {
        trackerWithoutStats()
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        val dead = torrent("Daca.2021.1080p", 0, 0)
        val unknown = torrent("Daca.2021.720p", -1, -1)
        val alive = torrent("Daca.2021.2160p", 12, 2)

        Assertions.assertThat(tse.rateResults(listOf(dead, unknown, alive), "Daca 2021")).containsExactly(alive)
    }

    @Test
    fun cachedTorrentsAreAskedForTheirStatsToo() {
        every { multifileHosterService.canTakeCached(any()) } returns true
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg<List<SearchHit>>().map { it.copy(seeder = 7) } }
        val cached = torrent("Daca.2021.1080p", -1, -1, "Premiumize")
        val uncached = torrent("Daca.2021.720p", -1, -1)

        val results = tse.rateResults(listOf(cached, uncached), "Daca 2021")

        Assertions.assertThat(results.map { it.seeder }).containsExactly(7, 7)
    }

    @Test
    fun releasesOfAnotherYearComeLastEvenIfTheyAreCached() {
        trackerWithoutStats()
        every { multifileHosterService.canTakeCached(any()) } returns true
        val tse = TorrentSearchEngineService(HttpHelper(), multifileHosterService, torrentInfoService, emptyList())
        fun named(name: String, seeder: Int, cachedAt: String? = null) = SearchHit(
            name = name, seeder = seeder, leecher = 2, sizeInMB = 2000.0,
            magnetUri = "magnet:?xt=urn:btih:" + String.format("%040x", name.hashCode().toLong() and 0xffffffffL),
            cached = listOfNotNull(cachedAt),
        )
        val older = named("Dobi.x.Dobi.1999.S01.1080p", 50, "Premiumize")
        val newer = named("Dobi.x.Dobi.2011.S01.1080p", 5)
        val noYear = named("Dobi.x.Dobi.S01.720p", 20, "Premiumize")

        val results = tse.rateResults(listOf(older, newer, noYear), "Dobi x Dobi S01", 2011)

        // cached ones first, but not the one of the other year
        Assertions.assertThat(results).containsExactly(noYear, newer, older)
        // without the year of the title the cached ones are on top, as before
        Assertions.assertThat(tse.rateResults(listOf(older, newer, noYear), "Dobi x Dobi S01").last()).isEqualTo(newer)
    }
}

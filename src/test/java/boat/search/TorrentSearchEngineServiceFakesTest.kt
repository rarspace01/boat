package boat.search

import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The search leaves out torrents without a video, those known as fakes and those whose files a hoster listed. */
internal class TorrentSearchEngineServiceFakesTest {

    private val cacheStateLookup: CacheStateLookup = mockk()
    private val torrentInfoService: TorrentInfoService = mockk()

    private class InMemoryFakeReleases : FakeReleases {
        val marked = mutableMapOf<String, String>()
        override fun fakesOf(infoHashes: Collection<String>): Set<String> = marked.keys.intersect(infoHashes.toSet())
        override fun markFake(infoHash: String, name: String, reason: String) {
            marked[infoHash] = reason
        }
    }

    private val fakeReleases = InMemoryFakeReleases()

    private fun hash(index: Int) = String.format("%040x", index.toLong() + 1)

    private fun torrent(index: Int) =
        SearchHit("E", name = "Daca.S01E0$index.1080p.WEB.x264", magnetUri = "magnet:?xt=urn:btih:" + hash(index), seeder = 10, leecher = 1, sizeInMB = 1000.0, size = "1 GB")

    private fun service(torrents: List<SearchHit>, filesById: Map<String, List<String>> = emptyMap()): TorrentSearchEngineService {
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg() }
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers {
            firstArg<List<SearchHit>>().map { hit -> filesById[hit.torrentId]?.let { hit.copy(cached = listOf("Torbox"), fileNames = it) } ?: hit }
        }
        every { cacheStateLookup.canTakeCached(any()) } returns true
        val engine = object : TorrentSearchEngine {
            override fun searchTorrents(searchName: String): List<SearchHit> = torrents
            override fun getBaseUrl(): String = "http://engine.test"
        }
        return TorrentSearchEngineService(HttpHelper(), cacheStateLookup, torrentInfoService, listOf(engine), fakeReleases = fakeReleases)
    }

    @Test
    fun shouldLeaveOutAndKeepACachedTorrentWithoutAVideo() {
        val fake = torrent(1)
        val episode = torrent(2)
        val service = service(listOf(fake, episode), mapOf(fake.torrentId to listOf("Daca.S01E01.exe"), episode.torrentId to listOf("Daca.S01E02.mkv")))

        assertThat(service.searchTorrents("Daca S01").map { it.name }).containsExactly(episode.name)
        assertThat(fakeReleases.marked.keys).containsExactly(hash(1))
        assertThat(fakeReleases.marked[hash(1)]).contains("Daca.S01E01.exe")
    }

    @Test
    fun shouldLeaveOutAKnownFake() {
        fakeReleases.marked[hash(1)] = "no video"
        val service = service(listOf(torrent(1), torrent(2)))

        assertThat(service.searchTorrents("Daca S01").map { it.name }).containsExactly(torrent(2).name)
    }

    @Test
    fun shouldKeepATorrentWhoseFilesAreUnknown() {
        val service = service(listOf(torrent(1)))

        assertThat(service.searchTorrents("Daca S01")).hasSize(1)
        assertThat(fakeReleases.marked).isEmpty()
    }

    @Test
    fun shouldSearchOnIfTheFakesCanNotBeRead() {
        val failing = object : FakeReleases {
            override fun fakesOf(infoHashes: Collection<String>): Set<String> = throw IllegalStateException("database down")
            override fun markFake(infoHash: String, name: String, reason: String) = throw IllegalStateException("database down")
        }
        val fake = torrent(1)
        every { torrentInfoService.refreshTorrentStats(any()) } answers { firstArg() }
        every { cacheStateLookup.getCachedStateOfTorrents(any()) } answers { firstArg<List<SearchHit>>().map { it.copy(fileNames = listOf("a.exe")) } }
        every { cacheStateLookup.canTakeCached(any()) } returns true
        val engine = object : TorrentSearchEngine {
            override fun searchTorrents(searchName: String): List<SearchHit> = listOf(fake, torrent(2))
            override fun getBaseUrl(): String = "http://engine.test"
        }
        val service = TorrentSearchEngineService(HttpHelper(), cacheStateLookup, torrentInfoService, listOf(engine), fakeReleases = failing)

        assertThat(service.searchTorrents("Daca S01")).isEmpty()
    }
}

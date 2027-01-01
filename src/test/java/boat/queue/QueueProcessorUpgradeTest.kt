package boat.queue

import boat.download.QueuedTorrentResult
import boat.download.TransferCommands
import boat.hoster.HosterGateway
import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.search.TorrentSearchEngineService.SearchResult
import boat.transfer.QualityUpgrade
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Entries of the queue for a title the library has, wanted in a better quality ([MediaItem.minimumHeight]). */
internal class QueueProcessorUpgradeTest {
    private val search: TorrentSearchEngineService = mockk()
    private val libraryIndex: LibraryIndex = mockk()
    private val queueService: QueueService = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val hosters: HosterGateway = mockk(relaxed = true)
    private val commands: TransferCommands = mockk()
    private val processor = QueueProcessor(search, libraryIndex, queueService, mockk(relaxed = true), mediaProxyService, hosters, commands)

    private val movie = MediaItem("Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-5}", minimumHeight = 1080)
    private val season = MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2, minimumHeight = 1080)

    @BeforeEach
    fun setUp() {
        every { hosters.freeActiveSlots(any()) } returns 10
        every { hosters.getRemainingTrafficInMB() } returns 200_000.0
        every { mediaProxyService.seriesImdbIdOf(any(), any()) } returns null
        // the library has all of it, that must not matter
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any(), any()) } returns listOf("old.720p.mkv")
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.NothingDownloadable
    }

    private fun queueHas(vararg items: MediaItem) = every { queueService.getQueue() } returns items.toList()

    private fun searchFinds(text: String, vararg names: String): List<SearchHit> =
        names.map { SearchHit(name = it) }.also { every { search.search(text, any()) } returns SearchResult(it, couldSearch = true) }

    @Test
    fun `should take only better releases of a movie the library has`() {
        queueHas(movie)
        val hits = searchFinds("Arapef 2009", "Arapef 2009 720p", "Arapef 2009 1080p", "Arapef 2009 DVDRip", "Arapef 2009 2160p", "Arapef 2009 1080p AI Upscale")
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.Added(hits[1], "Premiumize")

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(hits[1], hits[3]), "{tmdb-5}", MediaType.Movie, null, QualityUpgrade(1080)) }
        verify(exactly = 1) { queueService.remove(movie) }
    }

    @Test
    fun `should take 720p before anything better if that is wanted`() {
        val wanted = movie.copy(minimumHeight = 720)
        queueHas(wanted)
        val hits = searchFinds(
            "Arapef 2009", "Arapef 2009 2160p", "Arapef 2009 1080p", "Arapef 1990 720p", "Arapef 2009 720p x265", "Arapef 2009 480p", "Arapef 2009 720p",
        )

        processor.processNext()

        // the one of another year is another movie, it comes last although it is 720p
        val expected = listOf(hits[3], hits[5], hits[1], hits[0], hits[2])
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(expected, "{tmdb-5}", MediaType.Movie, null, QualityUpgrade(720)) }
    }

    @Test
    fun `should take a real better release before a fake in 720p`() {
        queueHas(movie.copy(minimumHeight = 720))
        val fake = SearchHit(name = "Arapef 2009 720p", sizeInMB = 3.0)
        val real = SearchHit(name = "Arapef 2009 1080p", sizeInMB = 5000.0)
        every { search.search("Arapef 2009", any()) } returns SearchResult(listOf(real, fake), couldSearch = true)

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(real, fake), any(), any(), any(), any()) }
    }

    @Test
    fun `should take a real better release before a screener in 720p`() {
        queueHas(movie.copy(minimumHeight = 720))
        val screener = SearchHit(name = "Arapef 2009 720p DVDSCR", sizeInMB = 3000.0)
        val real = SearchHit(name = "Arapef 2009 1080p", sizeInMB = 5000.0)
        every { search.search("Arapef 2009", any()) } returns SearchResult(listOf(real, screener), couldSearch = true)

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(real, screener), any(), any(), any(), any()) }
    }

    @Test
    fun `should still drop a missing title the library has`() {
        val plain = movie.copy(minimumHeight = null)
        queueHas(plain)

        processor.processNext()

        verify(exactly = 0) { search.search(any(), any()) }
        verify(exactly = 1) { queueService.remove(plain) }
    }

    @Test
    fun `should replace the whole season by a pack`() {
        queueHas(season)
        val hits = searchFinds("Dobi S02", "Dobi S02 720p", "Dobi S02 1080p")
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.Added(hits[1], "Premiumize")

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(hits[1]), "{tvdb-1}", MediaType.Series, 2, QualityUpgrade(1080)) }
    }

    @Test
    fun `should take the smallest good enough pack of a missing season`() {
        val missing = season.copy(minimumHeight = null)
        queueHas(missing)
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any(), any()) } returns emptyList()
        every { mediaProxyService.airedEpisodes("{tvdb-1}", any()) } returns setOf(2 to 1, 2 to 2)
        every { mediaProxyService.episodeRuntimes("{tvdb-1}", 2) } returns mapOf(1 to 45, 2 to 45)
        fun pack(name: String, gigabytes: Double) = SearchHit(name = name, sizeInMB = gigabytes * 1000, seeder = 3)
        val large = pack("Dobi S02 1080p x265 large", 8.0)
        val poor = pack("Dobi S02 1080p x265 poor", 1.0)
        val small = pack("Dobi S02 1080p x265", 2.5)
        every { search.search("Dobi S02", any()) } returns SearchResult(listOf(large, poor, small), couldSearch = true)

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(small, large, poor), "{tvdb-1}", MediaType.Series, 2, null) }
    }

    @Test
    fun `should queue the episodes in the better quality if there is no better pack`() {
        queueHas(season)
        searchFinds("Dobi S02", "Dobi S02 720p")
        every { mediaProxyService.airedEpisodes("{tvdb-1}", any()) } returns setOf(2 to 1, 2 to 2)

        processor.processNext()

        verify(exactly = 1) { queueService.addAll(listOf(season.copy(episode = 1), season.copy(episode = 2))) }
        verify(exactly = 1) { queueService.remove(season) }
    }

    @Test
    fun `should replace only the queued episodes by a pack taken for one of them`() {
        val second = season.copy(episode = 4)
        val missing = season.copy(episode = 7, minimumHeight = null)
        queueHas(season.copy(episode = 3), second, missing)
        searchFinds("Dobi S02E03", "Dobi S02E03 720p")
        val packs = searchFinds("Dobi S02", "Dobi S02 720p", "Dobi S02 1080p")
        every { commands.addQueuedTorrentToTransfer(listOf(packs[1]), any(), any(), any(), any()) } returns QueuedTorrentResult.Added(packs[1], "Premiumize")

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(packs[1]), "{tvdb-1}", MediaType.Series, 2, QualityUpgrade(1080, listOf(3, 4))) }
        // the pack brings the missing one too
        verify(exactly = 1) { queueService.remove(second) }
        verify(exactly = 1) { queueService.remove(missing) }
    }

    @Test
    fun `should keep the episodes wanted in a better quality if a pack is taken for missing ones`() {
        val missing = season.copy(minimumHeight = null)
        val better = season.copy(episode = 4)
        queueHas(missing, better)
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any(), any()) } returns emptyList()
        val hits = searchFinds("Dobi S02", "Dobi S02 720p")
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns QueuedTorrentResult.Added(hits[0], "Premiumize")

        processor.processNext()

        // the upload leaves out the episodes the library has, the better one would not come with it
        verify(exactly = 0) { queueService.remove(better) }
    }

    @Test
    fun `should take a movie whose releases have another year`() {
        queueHas(movie)
        searchFinds("Arapef 2009", "Kevu Arapefs 2009 1080p")
        val hit = SearchHit(name = "Arapef 2008 1080p")
        every { search.searchOnly("Arapef", any(), 2009, any()) } returns SearchResult(listOf(hit), couldSearch = true)

        processor.processNext()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(hit), "{tmdb-5}", MediaType.Movie, null, QualityUpgrade(1080)) }
    }

    @Test
    fun `should keep a movie which couldn't be searched without its year`() {
        queueHas(movie)
        searchFinds("Arapef 2009")
        every { search.searchOnly("Arapef", any(), 2009, any()) } returns SearchResult(emptyList(), couldSearch = false)

        processor.processNext()

        verify(exactly = 0) { queueService.remove(any()) }
    }
}

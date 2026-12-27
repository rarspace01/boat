package boat.web

import boat.download.TransferCommands
import boat.jobs.DownloadMonitor
import boat.jobs.ShutdownService
import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.QueueService
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.subscription.SubscriptionService
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.zip.GZIPOutputStream

/**
 * The pages have to load fast on a slow mobile connection: one request each, without scripts, stylesheets or fonts to fetch,
 * and a few KB as they are sent, gzipped.
 */
internal class WebPageSizeTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk()
    private val mediaProxyService: MediaProxyService = mockk {
        every { seriesImdbIdOf(any(), any()) } returns null
    }
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val queueService: QueueService = mockk {
        every { getQueue() } returns (1..10).map { MediaItem("Daca $it", year = 2000 + it, type = MediaType.Movie, id = "{tmdb-$it}") }
    }
    private val transferService: TransferService = mockk {
        every { getAll() } returns (1..20).map {
            Transfer(id = "t$it", hosterName = "Kolu.Pabi.S01E%02d.1080p.WEB-DL.DDP5.1.H.264-GRP".format(it), mediaTitle = "Kolu Pabi S01E%02d".format(it),
                remoteMediaId = "{tvdb-1}", source = "Torbox", transferStatus = if (it % 2 == 0) TransferStatus.DOWNLOADING_TO_MULTIHOSTER else TransferStatus.ADDED,
                progressInPercentage = 0.4, sizeInBytes = 1_200_000_000, eta = Duration.ofMinutes(12))
        }
    }
    private val subscriptionService: SubscriptionService = mockk(relaxed = true) {
        every { getAll() } returns emptyList()
    }
    private val searchController = SearchController(
        torrentSearchEngineService, mediaProxyService, libraryIndex, mockk<TransferCommands>(), queueService, mockk<DownloadMonitor>(), transferService = transferService,
    )
    private val progressController = ProgressController(mockk(), queueService, transferService, mockk<ShutdownService>(), subscriptionService, mockk<DownloadMonitor>())

    private val hits = (1..100).map { i ->
        SearchHit(
            "Knaben", name = "Kolu.Pabi.S01E%02d.1080p.WEB-DL.DDP5.1.H.264-GRP%d".format(i % 10 + 1, i), size = "1.2 GB", sizeInMB = 1200.0,
            seeder = 40 + i, leecher = 3, cached = if (i % 3 == 0) listOf("Torbox") else emptyList(),
            magnetUri = "magnet:?xt=urn:btih:%040x&dn=Kolu.Pabi.S01E01.1080p.WEB-DL&tr=udp%%3A%%2F%%2Ftracker.example.org%%3A1337%%2Fannounce".format(i),
            debugRating = "🔍1.00 * 📶1.00 * (🔦0.50 + 📦0.08 + 🚄1.00 (13.33) + 🧮1.50 - 🎬🎞H264☑️)",
        )
    }

    private fun gzipped(page: String): Int =
        ByteArrayOutputStream().also { bytes -> GZIPOutputStream(bytes).use { it.write(page.toByteArray()) } }.size()

    private fun assertLight(page: String, gzippedBudget: Int) {
        assertThat(gzipped(page)).describedAs("gzipped size").isLessThan(gzippedBudget)
        assertThat(page).doesNotContain("<script src", "rel=\"stylesheet\"", "@import", "@font-face", "url(")
    }

    @Test
    fun shouldKeepTheResultsOfAHundredReleasesSmall() {
        every { torrentSearchEngineService.searchTorrents("Kolu Pabi S01") } returns hits

        val page = searchController.queryPage(null, null, null, "Kolu Pabi S01", "{tvdb-1}", "Series", null)

        assertThat(page).contains("100 releases", "Show all 100 releases")
        assertLight(page, 6_000)
    }

    @Test
    fun shouldKeepTheProgressPageSmall() {
        val page = progressController.progress(null)

        assertThat(page).contains("Downloading at the hoster (10)", "Queue (10)")
        assertLight(page, 4_000)
    }

    @Test
    fun shouldKeepTheSearchPageTiny() {
        assertLight(searchController.search(), 2_000)
    }
}

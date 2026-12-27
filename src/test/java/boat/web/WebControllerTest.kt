package boat.web

import boat.web.html.html
import boat.web.ProgressController.Companion.queue
import boat.web.TransferHtml.transferControls
import boat.jobs.DownloadMonitor

import boat.media.MediaProxyService
import boat.library.CloudFileService
import boat.library.CloudService
import boat.queue.QueueService
import boat.download.DriveUploader
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.core.ConfigurationService
import boat.transfer.TransferService
import boat.search.TorrentSearchEngineService
import boat.media.MediaItem
import boat.queue.QueueEntry
import boat.media.MediaType
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.Authentication
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Base64

internal class WebControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk()
    private val cloudService: CloudService = mockk()
    private val mediaProxyService: MediaProxyService = mockk {
        every { seriesImdbIdOf(any(), any()) } returns null
    }
    private val transferCommands: TransferCommands = mockk()
    private val hosterGateway: HosterGateway = mockk()
    private val driveUploader: DriveUploader = mockk()
    private val queueService: QueueService = mockk()
    private val libraryIndex: boat.library.LibraryIndex = mockk()
    private val transferService: TransferService = mockk()
    private val configurationService: ConfigurationService = mockk()
    private val shutdownService: boat.jobs.ShutdownService = mockk()
    private val subscriptionService: boat.subscription.SubscriptionService = mockk(relaxed = true)
    private val jobs: DownloadMonitor = mockk(relaxed = true)

    private val searchController = SearchController(torrentSearchEngineService, mediaProxyService, libraryIndex, transferCommands, queueService, jobs)
    private val queueController = QueueController(mediaProxyService, queueService)
    private val progressController = ProgressController(transferCommands, queueService, transferService, shutdownService, subscriptionService, jobs)

    @Test
    fun shouldParseTrailingYearOfSearchListEntry() {
        assertThat(TitleQueries.splitSearchListEntry("Daca 1984")).isEqualTo("Daca" to 1984)
        assertThat(TitleQueries.splitSearchListEntry("Daca (2021)\r")).isEqualTo("Daca" to 2021)
        assertThat(TitleQueries.splitSearchListEntry("Ivakisaka.2010")).isEqualTo("Ivakisaka" to 2010)
    }

    @Test
    fun shouldKeepTitleWithoutPlausibleYear() {
        assertThat(TitleQueries.splitSearchListEntry("Bubes Rutepe 2049")).isEqualTo("Bubes Rutepe 2049" to null)
        assertThat(TitleQueries.splitSearchListEntry("1917")).isEqualTo("1917" to null)
        assertThat(TitleQueries.splitSearchListEntry("Ivakisaka")).isEqualTo("Ivakisaka" to null)
        assertThat(TitleQueries.splitSearchListEntry("   ")).isNull()
        assertThat(TitleQueries.splitSeason("Dobi S07")).isEqualTo("Dobi" to 7)
        assertThat(TitleQueries.splitSeason("Dobi (2001) Season 2")).isEqualTo("Dobi (2001)" to 2)
        assertThat(TitleQueries.splitSeason("Dobi")).isNull()
        assertThat(TitleQueries.splitSeason("Dobi 2")).isNull()
        assertThat(TitleQueries.splitSeasonEpisode("Dobi S05E11")).isEqualTo(Triple("Dobi", 5, 11))
        assertThat(TitleQueries.splitSeasonEpisode("Dobi.S05.E11")).isEqualTo(Triple("Dobi", 5, 11))
        assertThat(TitleQueries.splitSeasonEpisode("Dobi s5")).isEqualTo(Triple("Dobi", 5, null))
        assertThat(TitleQueries.splitSeasonEpisode("Dobi Season 2")).isEqualTo(Triple("Dobi", 2, null))
        assertThat(TitleQueries.splitSeasonEpisode("Dobi (2001) 3x07")).isEqualTo(Triple("Dobi (2001)", 3, 7))
        assertThat(TitleQueries.splitSeasonEpisode("Dobi")).isNull()
        assertThat(TitleQueries.splitSeasonEpisode("Dobi 2")).isNull()
        assertThat(TitleQueries.splitSeasonEpisode("Dobi S00")).isNull()
        val selection = QueueController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 7))
        assertThat(QueueController.decodeSelection(selection)?.season).isEqualTo(7)
        val episode = QueueController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 7, episode = 3))
        assertThat(QueueController.decodeSelection(episode)).extracting("season", "episode").containsExactly(7, 3)
        // an episode needs its season
        val noSeason = QueueController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", episode = 3))
        assertThat(QueueController.decodeSelection(noSeason)).isNull()
        assertThat(QueueEntry.idOf(MediaItem("Dobi", year = 2017, season = 7, episode = 3))).isEqualTo("Dobi (2017) S07E03")
    }

    @Test
    fun shouldAnswerABadRequestForADownloadWhichIsNotBase64() {
        val response = searchController.downloadTorrentToMultifileHoster("not base64!", null, null, null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        verify(exactly = 0) { transferCommands.addTorrentToTransfer(any(), any(), any()) }
    }

    @Test
    fun shouldTrimTheDirectDownloadUrlsAndSkipBlankOnes() {
        val added = mutableListOf<boat.search.SearchHit>()
        every { transferCommands.addTorrentToTransfer(capture(added), any(), any()) } returns true
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } answers { firstArg() }

        val response = searchController.downloadTorrentToMultifileHoster(null, " http://a.example/1.mkv , ,http://a.example/2.mkv,", null, null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(added.map { it.magnetUri }).containsExactly("http://a.example/1.mkv", "http://a.example/2.mkv")
        // the request only triggers the sync job, which sends them to the hoster
        verify(exactly = 1) { jobs.requestSync() }
    }

    @Test
    fun shouldKeepTheSizeOfThePickedSearchResult() {
        val added = mutableListOf<boat.search.SearchHit>()
        every { transferCommands.addTorrentToTransfer(capture(added), any(), any()) } returns true
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } answers { firstArg() }
        val magnet = Base64.getUrlEncoder().encodeToString("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2".toByteArray())

        searchController.downloadTorrentToMultifileHoster(magnet, null, null, null, 1_503_238_553)
        searchController.downloadTorrentToMultifileHoster(magnet, null, null, null, -5)
        searchController.downloadTorrentToMultifileHoster(magnet, null, null, null)

        assertThat(added.map { it.sizeInBytes }).containsExactly(1_503_238_553L, 0L, 0L)
    }

    @Test
    fun shouldQueueTheTitleIfTheTorrentCanNotBeAdded() {
        val queued = slot<MediaItem>()
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } answers { firstArg() }
        every { transferCommands.addTorrentToTransfer(any(), any(), any()) } returns false
        every { queueService.add(capture(queued)) } returns Unit
        val magnet = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Daca.2021.1080p.WEB-DL"

        val response = searchController.downloadTorrentToMultifileHoster(
            Base64.getUrlEncoder().encodeToString(magnet.toByteArray()), null, null, null
        )

        assertThat(queued.captured.title).isEqualTo("Daca")
        assertThat(queued.captured.year).isEqualTo(2021)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).startsWith("./progress?message=").contains("queued+instead")
        verify { torrentSearchEngineService.refreshCacheStateAndStats(match { it.single().magnetUri == magnet }) }
    }

    @Test
    fun shouldEscapeTheQueueOnTheProgressPage() {
        val html = html { queue(listOf(boat.media.MediaItem("<script>alert(1)</script>", year = 2000))) }

        assertThat(html).doesNotContain("<script>").contains("Queue (1)", "&lt;script&gt;")
    }

    @Test
    fun shouldShowTheMediaIdsOfTheQueueIfThereAreAny() {
        val html = html { queue(listOf(
            boat.media.MediaItem("Mock Movie", year = 2001, type = boat.media.MediaType.Movie, id = "{tmdb-27205}"),
            boat.media.MediaItem("Mock Show", type = boat.media.MediaType.Series, id = "{tvdb-81189}"),
            boat.media.MediaItem("No Id", year = 2002),
            boat.media.MediaItem("Odd Id", id = "<b>x</b>"),
        )) }

        assertThat(html).contains(
            "Mock Movie [2001] [Movie] <a href=\"https://www.themoviedb.org/movie/27205\" target=\"_blank\" rel=\"noopener noreferrer\">{tmdb-27205}</a>",
            ">{tvdb-81189}</a>",
            "No Id [2002]</div>",
            "Odd Id &lt;b&gt;x&lt;/b&gt;</div>",
        )
        assertThat(html).doesNotContain("<b>x</b>")
    }

    @Test
    fun shouldShowRestartAndDeleteControlsForTransfer() {
        val transfer = Transfer(id = "id-1", hosterName = "Ivakisaka", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED)

        val controls = html { transferControls(transfer) }

        assertThat(controls).contains("action=\"./transferRestart\"", "action=\"./transferDelete\"", "value=\"id-1\"", "method=\"post\"")
    }

    @Test
    fun shouldNotShowControlsWhileUploadingToDrive() {
        val transfer = Transfer(id = "id-1", hosterName = "Ivakisaka", transferStatus = TransferStatus.UPLOADING_TO_DRIVE)

        assertThat(html { transferControls(transfer) }).isEmpty()
    }

    @Test
    fun shouldRedirectToProgressPageWithMessageAfterDelete() {
        every { transferCommands.deleteTransfer("id-1") } returns "deleted Ivakisaka & co"

        val response = progressController.deleteTransfer("id-1")

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress?message=deleted+Ivakisaka+%26+co")
    }

    @Test
    fun shouldRedirectToProgressPageWithMessageAfterRestart() {
        every { transferCommands.restartTransfer("id-1") } returns "restarted Ivakisaka"

        val response = progressController.restartTransfer("id-1")

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress?message=restarted+Ivakisaka")
    }

    private fun preview(searchList: String?, authentication: Authentication? = null): String {
        val response = MockHttpServletResponse()
        queueController.queueList(searchList, response, authentication)
        return response.contentAsString
    }

    private val daca = MediaItem("Daca", "Daca", 1984, MediaType.Movie, "{tmdb-1}")

    @Test
    fun shouldPreviewTheSearchListWithoutQueueingAnything() {
        every { mediaProxyService.findExactMatch("Daca", 1984) } returns daca
        every { mediaProxyService.findExactMatch("Ivakisaka", null) } returns null

        val response = preview("Daca 1984\nIvakisaka\n</head>\n\n")

        assertThat(response).contains("action=\"./queueConfirm\"", "Daca (1984) [Movie]", QueueController.encodeSelection(daca))
            .contains("Not found, not queued", "./query?qq=Ivakisaka", "1 line(s) skipped", "value=\"Queue selected\"")
        verify(exactly = 0) { queueService.addAll(any()) }
        verify(exactly = 2) { mediaProxyService.findExactMatch(any(), any()) }
    }

    @Test
    fun shouldSendEveryRowAsSoonAsItsLineIsLookedUp() {
        val response = MockHttpServletResponse()
        var firstRowWasSent = false
        every { mediaProxyService.findExactMatch("Daca", 1984) } returns daca
        every { mediaProxyService.findExactMatch("Ivakisaka", null) } answers {
            // this lookup only ends after the row of the first line is on its way
            val end = System.currentTimeMillis() + 5_000
            while (!firstRowWasSent && System.currentTimeMillis() < end) {
                firstRowWasSent = response.isCommitted && response.contentAsString.contains("Daca (1984)")
                Thread.sleep(10)
            }
            null
        }

        queueController.queueList("Daca 1984\nIvakisaka", response)

        assertThat(firstRowWasSent).isTrue()
        assertThat(response.getHeader("X-Accel-Buffering")).isEqualTo("no")
    }

    @Test
    fun shouldShowALineWhoseLookupFailsAsNotFound() {
        every { mediaProxyService.findExactMatch("Ivakisaka", null) } throws IllegalStateException("no answer")

        assertThat(preview("Ivakisaka")).contains("Not found, not queued", "Nothing to queue", "</html>")
    }

    @Test
    fun shouldRejectTheSourceOfAWebPage() {
        val response = preview("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<title>Daca</title>")

        assertThat(response).contains("source of a web page")
        verify(exactly = 0) { mediaProxyService.findExactMatch(any(), any()) }
    }

    @Test
    fun shouldRejectATooLongSearchList() {
        val response = preview((1..101).joinToString("\n") { "Daca $it" })

        assertThat(response).contains("101 lines, at most 100")
        verify(exactly = 0) { mediaProxyService.findExactMatch(any(), any()) }
    }

    @Test
    fun shouldAllowAdminsLongerSearchLists() {
        val admin = UsernamePasswordAuthenticationToken("admin", "", listOf(SimpleGrantedAuthority("ROLE_ADMIN")))
        every { mediaProxyService.findExactMatch(any(), any()) } returns null
        every { queueService.addAll(any()) } returns Unit
        val selections = (1..150).map { QueueController.encodeSelection(MediaItem("Daca $it", type = MediaType.Movie, id = "{tmdb-$it}")) }

        assertThat(preview((1..101).joinToString("\n") { "Daca $it" }, admin)).contains("Not found")
        assertThat(preview((1..1001).joinToString("\n") { "Daca $it" }, admin)).contains("at most 1000")
        assertThat(queueController.searchList(admin)).contains("at most 1000")
        assertThat(queueController.searchList()).contains("at most 100)")
        queueController.queueConfirm(selections, admin)
        queueController.queueConfirm(selections)

        verify(exactly = 1) { queueService.addAll(match { it.size == 150 }) }
        verify(exactly = 1) { queueService.addAll(match { it.size == 100 }) }
    }

    @Test
    fun shouldNotTakeMarkupScriptsOrUrlsForTitles() {
        listOf("</head>", "<div id=\"container\">", "autoOpen: false, {", "var a = 1;", "//if (top != self)", "https://example.org/list", "---")
            .forEach { assertThat(QueueController.isPlausibleTitle(it)).describedAs(it).isFalse() }
        listOf("Daca", "1917", "Daca: Ivakisaka (2021)", "Daca & Co.").forEach {
            assertThat(QueueController.isPlausibleTitle(it)).describedAs(it).isTrue()
        }
    }

    @Test
    fun shouldQueueTheSelectedTitlesOnly() {
        every { queueService.addAll(any()) } returns Unit
        val unmatched = QueueController.encodeSelection(MediaItem("Ivakisaka", type = MediaType.Other))

        val response = queueController.queueConfirm(listOf(QueueController.encodeSelection(daca), unmatched, "not base64!"))

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        verify(exactly = 1) { queueService.addAll(listOf(daca)) }
    }

    @Test
    fun shouldLeaveTheShutdownToTheServiceWhichWaitsForTheUpload() {
        every { shutdownService.shutdownWhenNoUploadIsRunning(any()) } returns "shutting down/restarting after the running upload (at most 60 min)"

        assertThat(progressController.shutdownServer()).contains("after the running upload")
    }

    @Test
    fun shouldRemoveAndClearQueueEntries() {
        every { queueService.removeById("Daca (1984)") } returns Unit
        every { queueService.clear() } returns 3

        assertThat(queueController.removeFromQueue("Daca (1984)").statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(queueController.clearQueue().headers.getFirst(HttpHeaders.LOCATION)).contains("removed+3+entries")
        assertThat(html { queue(listOf(daca)) })
            .contains("action=\"./queueClear\"", "action=\"./queueRemove\"", "value=\"Daca (1984) {tmdb-1}\"", WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT)
    }

    @Test
    fun shouldRejectEmptySearchList() {
        assertThat(preview("")).contains("nothing to search")
        assertThat(preview(null)).contains("nothing to search")
    }

    @Test
    fun shouldRedirectTheFormerDebugPageToTheProgressPage() {
        val response = progressController.debugRedirect(null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress")
        assertThat(progressController.debugRedirect("deleted A & B").headers.getFirst(HttpHeaders.LOCATION))
            .isEqualTo("./progress?message=deleted+A+%26+B")
    }
}

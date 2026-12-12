package boat

import boat.info.MediaProxyService
import boat.library.CloudFileService
import boat.library.CloudService
import boat.info.QueueService
import boat.multifileHoster.MultifileHosterService
import boat.services.ConfigurationService
import boat.services.TransferService
import boat.torrent.TorrentSearchEngineService
import boat.info.MediaItem
import boat.model.QueueEntry
import boat.info.MediaType
import boat.model.Transfer
import boat.model.TransferStatus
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

internal class BoatControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk()
    private val cloudService: CloudService = mockk()
    private val mediaProxyService: MediaProxyService = mockk {
        every { seriesImdbIdOf(any(), any()) } returns null
    }
    private val multifileHosterService: MultifileHosterService = mockk()
    private val queueService: QueueService = mockk()
    private val libraryIndex: boat.library.LibraryIndex = mockk()
    private val transferService: TransferService = mockk()
    private val configurationService: ConfigurationService = mockk()
    private val shutdownService: boat.services.ShutdownService = mockk()
    private val jobs: DownloadMonitor = mockk(relaxed = true)

    private val boatController = BoatController(
        torrentSearchEngineService,
        cloudService,
        mediaProxyService,
        multifileHosterService,
        queueService,
        libraryIndex,
        transferService,
        configurationService,
        shutdownService,
        jobs,
    )

    @Test
    fun shouldParseTrailingYearOfSearchListEntry() {
        assertThat(BoatController.splitSearchListEntry("Daca 1984")).isEqualTo("Daca" to 1984)
        assertThat(BoatController.splitSearchListEntry("Daca (2021)\r")).isEqualTo("Daca" to 2021)
        assertThat(BoatController.splitSearchListEntry("Ivakisaka.2010")).isEqualTo("Ivakisaka" to 2010)
    }

    @Test
    fun shouldKeepTitleWithoutPlausibleYear() {
        assertThat(BoatController.splitSearchListEntry("Bubes Rutepe 2049")).isEqualTo("Bubes Rutepe 2049" to null)
        assertThat(BoatController.splitSearchListEntry("1917")).isEqualTo("1917" to null)
        assertThat(BoatController.splitSearchListEntry("Ivakisaka")).isEqualTo("Ivakisaka" to null)
        assertThat(BoatController.splitSearchListEntry("   ")).isNull()
        assertThat(BoatController.splitSeason("Dobi S07")).isEqualTo("Dobi" to 7)
        assertThat(BoatController.splitSeason("Dobi (2001) Season 2")).isEqualTo("Dobi (2001)" to 2)
        assertThat(BoatController.splitSeason("Dobi")).isNull()
        assertThat(BoatController.splitSeason("Dobi 2")).isNull()
        assertThat(BoatController.splitSeasonEpisode("Dobi S05E11")).isEqualTo(Triple("Dobi", 5, 11))
        assertThat(BoatController.splitSeasonEpisode("Dobi.S05.E11")).isEqualTo(Triple("Dobi", 5, 11))
        assertThat(BoatController.splitSeasonEpisode("Dobi s5")).isEqualTo(Triple("Dobi", 5, null))
        assertThat(BoatController.splitSeasonEpisode("Dobi Season 2")).isEqualTo(Triple("Dobi", 2, null))
        assertThat(BoatController.splitSeasonEpisode("Dobi (2001) 3x07")).isEqualTo(Triple("Dobi (2001)", 3, 7))
        assertThat(BoatController.splitSeasonEpisode("Dobi")).isNull()
        assertThat(BoatController.splitSeasonEpisode("Dobi 2")).isNull()
        assertThat(BoatController.splitSeasonEpisode("Dobi S00")).isNull()
        val selection = BoatController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 7))
        assertThat(BoatController.decodeSelection(selection)?.season).isEqualTo(7)
        val episode = BoatController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 7, episode = 3))
        assertThat(BoatController.decodeSelection(episode)).extracting("season", "episode").containsExactly(7, 3)
        // an episode needs its season
        val noSeason = BoatController.encodeSelection(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", episode = 3))
        assertThat(BoatController.decodeSelection(noSeason)).isNull()
        assertThat(QueueEntry.idOf(MediaItem("Dobi", year = 2017, season = 7, episode = 3))).isEqualTo("Dobi (2017) S07E03")
    }

    @Test
    fun shouldAnswerABadRequestForADownloadWhichIsNotBase64() {
        val response = boatController.downloadTorrentToMultifileHoster("not base64!", null, null, null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        verify(exactly = 0) { multifileHosterService.addTorrentToTransfer(any(), any(), any()) }
    }

    @Test
    fun shouldTrimTheDirectDownloadUrlsAndSkipBlankOnes() {
        val added = mutableListOf<boat.torrent.Torrent>()
        every { multifileHosterService.addTorrentToTransfer(capture(added), any(), any()) } returns true
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } returns Unit

        val response = boatController.downloadTorrentToMultifileHoster(null, " http://a.example/1.mkv , ,http://a.example/2.mkv,", null, null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(added.map { it.magnetUri }).containsExactly("http://a.example/1.mkv", "http://a.example/2.mkv")
        // the request only triggers the sync job, which sends them to the hoster
        verify(exactly = 1) { jobs.requestSync() }
        verify(exactly = 0) { multifileHosterService.addTransfersToDownloadQueue() }
    }

    @Test
    fun shouldQueueTheTitleIfTheTorrentCanNotBeAdded() {
        val queued = slot<MediaItem>()
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } returns Unit
        every { multifileHosterService.addTorrentToTransfer(any(), any(), any()) } returns false
        every { queueService.add(capture(queued)) } returns Unit
        val magnet = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Daca.2021.1080p.WEB-DL"

        val response = boatController.downloadTorrentToMultifileHoster(
            Base64.getUrlEncoder().encodeToString(magnet.toByteArray()), null, null, null
        )

        assertThat(queued.captured.title).isEqualTo("Daca")
        assertThat(queued.captured.year).isEqualTo(2021)
        assertThat(response.body).contains("queued instead")
        verify { torrentSearchEngineService.refreshCacheStateAndStats(match { it.single().magnetUri == magnet }) }
    }

    @Test
    fun shouldEscapeTheQueueOnTheInfoPage() {
        val html = BoatController.queueHtml(listOf(boat.info.MediaItem("<script>alert(1)</script>", year = 2000)))

        assertThat(html).doesNotContain("<script>").contains("Queue [1]", "&lt;script&gt;")
    }

    @Test
    fun shouldShowTheMediaIdsOfTheQueueIfThereAreAny() {
        val html = BoatController.queueHtml(listOf(
            boat.info.MediaItem("Mock Movie", year = 2001, type = boat.info.MediaType.Movie, id = "{tmdb-27205}"),
            boat.info.MediaItem("Mock Show", type = boat.info.MediaType.Series, id = "{tvdb-81189}"),
            boat.info.MediaItem("No Id", year = 2002),
            boat.info.MediaItem("Odd Id", id = "<b>x</b>"),
        ))

        assertThat(html).contains(
            "Mock Movie [2001] [Movie] <a href=\"https://www.themoviedb.org/movie/27205\" target=\"_blank\" rel=\"noopener noreferrer\">{tmdb-27205}</a>",
            ">{tvdb-81189}</a>",
            "No Id [2002] <form",
            "Odd Id &lt;b&gt;x&lt;/b&gt; <form",
        )
        assertThat(html).doesNotContain("<b>x</b>")
    }

    @Test
    fun shouldShowRestartAndDeleteControlsForTransfer() {
        val transfer = Transfer(id = "id-1", name = "Ivakisaka", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED)

        val controls = BoatController.transferControls(transfer)

        assertThat(controls).contains("action=\"./transferRestart\"", "action=\"./transferDelete\"", "value=\"id-1\"", "method=\"post\"")
    }

    @Test
    fun shouldNotShowControlsWhileUploadingToDrive() {
        val transfer = Transfer(id = "id-1", name = "Ivakisaka", transferStatus = TransferStatus.UPLOADING_TO_DRIVE)

        assertThat(BoatController.transferControls(transfer)).isEmpty()
    }

    @Test
    fun shouldRedirectToInfoPageWithMessageAfterDelete() {
        every { multifileHosterService.deleteTransfer("id-1") } returns "deleted Ivakisaka & co"

        val response = boatController.deleteTransfer("id-1")

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./info?message=deleted+Ivakisaka+%26+co")
    }

    @Test
    fun shouldRedirectToInfoPageWithMessageAfterRestart() {
        every { multifileHosterService.restartTransfer("id-1") } returns "restarted Ivakisaka"

        val response = boatController.restartTransfer("id-1")

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./info?message=restarted+Ivakisaka")
    }

    private fun preview(searchList: String?, authentication: Authentication? = null): String {
        val response = MockHttpServletResponse()
        boatController.queueList(searchList, response, authentication)
        return response.contentAsString
    }

    private val daca = MediaItem("Daca", "Daca", 1984, MediaType.Movie, "{tmdb-1}")

    @Test
    fun shouldPreviewTheSearchListWithoutQueueingAnything() {
        every { mediaProxyService.findExactMatch("Daca", 1984) } returns daca
        every { mediaProxyService.findExactMatch("Ivakisaka", null) } returns null

        val response = preview("Daca 1984\nIvakisaka\n</head>\n\n")

        assertThat(response).contains("action=\"./queueConfirm\"", "Daca (1984) [Movie]", BoatController.encodeSelection(daca))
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

        boatController.queueList("Daca 1984\nIvakisaka", response)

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
        val selections = (1..150).map { BoatController.encodeSelection(MediaItem("Daca $it", type = MediaType.Movie, id = "{tmdb-$it}")) }

        assertThat(preview((1..101).joinToString("\n") { "Daca $it" }, admin)).contains("Not found")
        assertThat(preview((1..1001).joinToString("\n") { "Daca $it" }, admin)).contains("at most 1000")
        assertThat(boatController.searchList(admin)).contains("at most 1000")
        assertThat(boatController.searchList()).contains("at most 100)")
        boatController.queueConfirm(selections, admin)
        boatController.queueConfirm(selections)

        verify(exactly = 1) { queueService.addAll(match { it.size == 150 }) }
        verify(exactly = 1) { queueService.addAll(match { it.size == 100 }) }
    }

    @Test
    fun shouldNotTakeMarkupScriptsOrUrlsForTitles() {
        listOf("</head>", "<div id=\"container\">", "autoOpen: false, {", "var a = 1;", "//if (top != self)", "https://example.org/list", "---")
            .forEach { assertThat(BoatController.isPlausibleTitle(it)).describedAs(it).isFalse() }
        listOf("Daca", "1917", "Daca: Ivakisaka (2021)", "Daca & Co.").forEach {
            assertThat(BoatController.isPlausibleTitle(it)).describedAs(it).isTrue()
        }
    }

    @Test
    fun shouldQueueTheSelectedTitlesOnly() {
        every { queueService.addAll(any()) } returns Unit
        val unmatched = BoatController.encodeSelection(MediaItem("Ivakisaka", type = MediaType.Other))

        val response = boatController.queueConfirm(listOf(BoatController.encodeSelection(daca), unmatched, "not base64!"))

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        verify(exactly = 1) { queueService.addAll(listOf(daca)) }
    }

    @Test
    fun shouldLeaveTheShutdownToTheServiceWhichWaitsForTheUpload() {
        every { shutdownService.shutdownWhenNoUploadIsRunning(any()) } returns "shutting down/restarting after the running upload (at most 60 min)"

        assertThat(boatController.shutdownServer()).contains("after the running upload")
    }

    @Test
    fun shouldRemoveAndClearQueueEntries() {
        every { queueService.removeById("Daca (1984)") } returns Unit
        every { queueService.clear() } returns 3

        assertThat(boatController.removeFromQueue("Daca (1984)").statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(boatController.clearQueue().headers.getFirst(HttpHeaders.LOCATION)).contains("removed+3+entries")
        assertThat(BoatController.queueHtml(listOf(daca)))
            .contains("action=\"./queueClear\"", "action=\"./queueRemove\"", "value=\"Daca (1984) {tmdb-1}\"", BoatController.CONFIRM_CLEAR_QUEUE_SCRIPT)
    }

    @Test
    fun shouldRejectEmptySearchList() {
        assertThat(preview("")).contains("nothing to search")
        assertThat(preview(null)).contains("nothing to search")
    }

    @Test
    fun shouldRedirectTheFormerDebugPageToTheInfoPage() {
        val response = boatController.debugRedirect(null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./info")
        assertThat(boatController.debugRedirect("deleted A & B").headers.getFirst(HttpHeaders.LOCATION))
            .isEqualTo("./info?message=deleted+A+%26+B")
    }
}

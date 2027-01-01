package boat.web

import boat.download.TransferCommands
import boat.jobs.DownloadMonitor
import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.QueueService
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.releases.TorrentType
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Base64

/** The search with form parameters which are missing, blank, zero or don't fit together. */
internal class SearchControllerFormParametersTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk()
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk()
    private val transferCommands: TransferCommands = mockk()
    private val queueService: QueueService = mockk(relaxed = true)
    private val searchController = SearchController(
        torrentSearchEngineService, mediaProxyService, libraryIndex, transferCommands, queueService, mockk<DownloadMonitor>(relaxed = true)
    )

    @BeforeEach
    fun setUp() {
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns emptyList()
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any(), any(), withDubbed = any()) } returns emptyList()
    }

    @Test
    fun shouldTellThatThereIsNothingToSearch() {
        assertThat(searchController.queryPage(null, null, null, null, null, null, null)).contains("Nothing to search, enter a title.")
        assertThat(searchController.queryPage(" ", "", null, " ", null, null, null)).contains("Nothing to search, enter a title.")
    }

    @Test
    fun shouldTellThatNoMediaWasFound() {
        every { mediaProxyService.searchWithTrailingYear("Kuvelo") } returns emptyList()

        assertThat(searchController.queryPage("Kuvelo", null, null, null, null, null, null)).contains("No movie or series found")
    }

    @Test
    fun shouldShowATitleWithoutYearTypeOrId() {
        every { mediaProxyService.searchWithTrailingYear("Kuvelo") } returns listOf(MediaItem("Kuvelo"))
        every { mediaProxyService.seasonCountOf(any()) } returns 0

        val html = searchController.queryPage("Kuvelo", null, null, null, null, null, null)

        assertThat(html).contains("<a href=\"?t=Kuvelo\"><strong>Kuvelo</strong></a>")
        assertThat(html).doesNotContain("&amp;s=1")
    }

    @Test
    fun shouldIgnoreABlankMediaIdAndAnUnknownType() {
        val html = searchController.queryPage(null, null, null, "Kuvelo", " ", "Opera", null)

        assertThat(html).doesNotContain("name=\"mid\"", "name=\"mt\"")
        verify { mediaProxyService.seriesImdbIdOf(null, null) }
    }

    @Test
    fun shouldKeepTheMediaOfTheSearchInTheForm() {
        val html = searchController.queryPage(null, null, null, "Kolu Pabi", "{tvdb-5}", "Series", null, 2001)

        assertThat(html).contains("name=\"mid\" value=\"{tvdb-5}\"", "name=\"mt\" value=\"Series\"", "name=\"my\" value=\"2001\"")
    }

    @Test
    fun shouldIgnoreSeasonZeroAndAnEpisodeWithoutSeason() {
        searchController.queryPage(null, "Kolu Pabi", 2001, null, null, null, 0, null, 3)

        verify { torrentSearchEngineService.searchTorrents("Kolu Pabi 2001", any(), 2001) }
    }

    @Test
    fun shouldIgnoreEpisodeZero() {
        searchController.queryPage(null, "Kolu Pabi", null, null, null, null, 2, null, 0)

        verify { torrentSearchEngineService.searchTorrents("Kolu Pabi S02", any(), any()) }
    }

    @Test
    fun shouldOfferTheSearchWithTheMediaOfTheFilesFound() {
        every { libraryIndex.findExistingFilesOf("Kolu Pabi", "{tvdb-5}", 2, 3, TorrentType.SERIES_SHOWS, withDubbed = true) } returns listOf("Series-Shows/K/Kolu Pabi/Season 2/Kolu Pabi.S02E03.mkv")

        val html = searchController.queryPage(null, "Kolu Pabi", null, null, "{tvdb-5}", "Series", 2, 2001, 3)

        assertThat(html).contains("Already in the library", "Kolu Pabi.S02E03.mkv")
        assertThat(html).contains("?q=Kolu+Pabi+S02E03&amp;mid=%7Btvdb-5%7D&amp;mt=Series&amp;my=2001")
    }

    @Test
    fun shouldOfferTheSearchWithoutMediaOfTheFilesFound() {
        every { libraryIndex.findExistingFilesOf("Kuvelo", null, null, null, withDubbed = true) } returns listOf("Movies/K/Kuvelo.mkv")

        assertThat(searchController.queryPage(null, "Kuvelo", null, null, null, null, null)).contains("<a href=\"?q=Kuvelo\" class=\"button\">Search anyway</a>")
    }

    @Test
    fun shouldOnlyShowTheSeasonOfASeriesFoundBySeasonAndEpisode() {
        val movie = MediaItem("Kolu Pabi", year = 2003, type = MediaType.Movie, id = "{tmdb-9}")
        val series = MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}")
        every { mediaProxyService.searchWithTrailingYear("Kolu Pabi") } returns listOf(movie, series)
        every { mediaProxyService.seasonCountOf(series) } returns 2

        val html = searchController.queryPage("Kolu Pabi S02", null, null, null, null, null, null)

        assertThat(html).contains("<strong>Kolu Pabi (2001) S02</strong>", "Series · {tvdb-5}", "&amp;s=2\">", ">S1</a>", ">S2</a>")
        assertThat(html).doesNotContain("[Movie]")
    }

    @Test
    fun shouldSearchTheWholeNameIfNoSeriesIsFoundForSeasonAndEpisode() {
        every { mediaProxyService.searchWithTrailingYear("Kolu Pabi") } returns emptyList()
        every { mediaProxyService.searchWithTrailingYear("Kolu Pabi S02E03") } returns listOf(MediaItem("Kolu Pabi S02E03", type = MediaType.Movie))

        assertThat(searchController.queryPage("Kolu Pabi S02E03", null, null, null, null, null, null)).contains("<strong>Kolu Pabi S02E03</strong></a><div class=\"meta\">Movie</div>")
    }

    @Test
    fun shouldQueueTheMediaOfTheIdIfATorrentCanNotBeAdded() {
        val show = MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}")
        val queued = slot<MediaItem>()
        every { torrentSearchEngineService.refreshCacheStateAndStats(any()) } answers { firstArg() }
        every { transferCommands.addTorrentToTransfer(any(), "{tvdb-5}", MediaType.Series) } returns false
        every { mediaProxyService.findByRemoteMediaId("{tvdb-5}", any(), MediaType.Series) } returns show
        every { queueService.add(capture(queued)) } returns Unit
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=Kolu.Pabi.S01.1080p"

        searchController.downloadTorrentToMultifileHoster(Base64.getUrlEncoder().encodeToString(magnet.toByteArray()), null, "{tvdb-5}", "Series")

        assertThat(queued.captured).isEqualTo(show)
    }

    @Test
    fun shouldAddNothingWithoutAnyUrl() {
        every { torrentSearchEngineService.refreshCacheStateAndStats(emptyList()) } returns emptyList()

        val response = searchController.downloadTorrentToMultifileHoster("", null, " ", null)

        assertThat(response.headers.getFirst(org.springframework.http.HttpHeaders.LOCATION)).isEqualTo("./progress?message=Nothing+to+download")
    }

    private val none = TorrentSearchEngineService.SearchResult(emptyList(), couldSearch = true)

    private fun selectMovie() = searchController.queryPage(null, "Kolu Pabi", 2001, null, "{tmdb-5}", "Movie", null)

    @Test
    fun shouldShowTheReleasesOfAnotherYearOfTheMovie() {
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns null
        every { mediaProxyService.otherYearsOf(any()) } returns listOf(1999)
        every { torrentSearchEngineService.searchOnly("Kolu Pabi 1999", any(), 1999, any()) } returns
            TorrentSearchEngineService.SearchResult(listOf(SearchHit(name = "Kolu.Pabi.1999.1080p")), couldSearch = true)

        assertThat(selectMovie()).contains("Nothing found with the year 2001, but with 1999", "Kolu.Pabi.1999.1080p").doesNotContain("No releases found")
    }

    @Test
    fun shouldSearchASelectedMovieWithoutItsYearOnlyIfNothingFits() {
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns null
        every { torrentSearchEngineService.searchOnly("Kolu Pabi", any(), 2001, any()) } returns none
        assertThat(selectMovie()).contains("No releases found")
        verify(exactly = 1) { torrentSearchEngineService.searchOnly("Kolu Pabi", any(), 2001, any()) }

        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns listOf(SearchHit(name = "Kolu.Pabi.2001.1080p"))
        assertThat(selectMovie()).contains("Kolu.Pabi.2001.1080p").doesNotContain("Nothing found with the year")
        verify(exactly = 1) { torrentSearchEngineService.searchOnly(any(), any(), any(), any()) }
    }
}

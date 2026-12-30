package boat.web

import boat.jobs.DownloadMonitor

import boat.library.LibraryIndex
import boat.core.BoatSettings
import io.mockk.spyk
import boat.library.CloudFileService
import boat.library.CloudService
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.QueueService
import boat.download.DriveUploader
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.core.ConfigurationService
import boat.transfer.TransferService
import boat.search.SearchHit
import boat.mediathek.MediathekEntry
import boat.mediathek.MediathekSearch
import boat.media.TheTVDBService.EpisodeTitle
import boat.search.TorrentRating
import boat.search.TorrentSearchEngineService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import boat.web.admin.AdminController
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder

internal class SearchControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk()
    private val cloudService: CloudService = mockk()
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(mockk(), BoatSettings { null }))
    private val mediaProxyService: MediaProxyService = mockk {
        every { seriesImdbIdOf(any(), any()) } returns null
    }

    private val searchController = SearchController(
        torrentSearchEngineService, mediaProxyService, libraryIndex, mockk<TransferCommands>(), mockk<QueueService>(), mockk<DownloadMonitor>()
    )

    private val daca = MediaItem("Daca", "Daca", 2021, MediaType.Movie, "{tmdb-438631}")
    private val dark = MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-334824}")
    private val office = MediaItem("The Osugol", "The Osugol", 2005, MediaType.Series, "{tmdb-2316}")

    private fun search(items: List<MediaItem>, seasons: Map<MediaItem, Int?> = emptyMap()): String {
        every { mediaProxyService.searchWithTrailingYear("x") } returns items
        every { mediaProxyService.seasonCountOf(any()) } answers { seasons[firstArg()] }
        return searchController.queryPage("x", null, null, null, null, null, null)
    }

    @Test
    fun shouldLinkTheTitlesToTmdbAndTvdbToCheckThem() {
        val html = search(listOf(daca, dark, office))

        assertThat(html).contains("href=\"https://www.themoviedb.org/movie/438631\"")
        assertThat(html).contains("href=\"https://thetvdb.com/dereferrer/series/334824\"")
        assertThat(html).contains("href=\"https://www.themoviedb.org/tv/2316\"")
        // after the title, which still starts a normal search
        assertThat(html).contains("<a href=\"?t=Daca&amp;y=2021&amp;mid=%7Btmdb-438631%7D&amp;mt=Movie\"><strong>Daca (2021)</strong></a><div class=\"meta\">Movie · {tmdb-438631} · <a href=\"https://www.themoviedb.org/movie/438631\"")
    }

    @Test
    fun shouldShowThePostersOfAtMostThreeResults() {
        val withPoster = MediaItem("Daca", "Daca", 2021, MediaType.Movie, "{tmdb-438631}").apply { posterUrl = "https://image.tmdb.org/t/p/w185/abc.jpg" }
        val tvdbPoster = MediaItem("Dobi", "Dobi", 2017, MediaType.Series, "{tvdb-334824}").apply { posterUrl = "https://artworks.thetvdb.com/banners/posters/1.jpg" }

        val html = search(listOf(withPoster, tvdbPoster, office))

        // the poster left of the title selects the title like the title itself, a result without one is shown as before
        assertThat(html).contains("<div class=\"item\"><a href=\"?t=Daca&amp;y=2021&amp;mid=%7Btmdb-438631%7D&amp;mt=Movie\" aria-hidden=\"true\" tabindex=\"-1\"><img alt=\"\" src=\"https://image.tmdb.org/t/p/w185/abc.jpg\" class=\"poster\" loading=\"lazy\" referrerpolicy=\"no-referrer\"></a><div class=\"main\"><a href=\"?t=Daca&amp;y=2021&amp;mid=%7Btmdb-438631%7D&amp;mt=Movie\"><strong>Daca (2021)")
        assertThat(html).contains("src=\"https://artworks.thetvdb.com/banners/posters/1.jpg\"")
        assertThat(html.split("<img ")).hasSize(3)
        assertThat(html).contains("<div class=\"item\"><div class=\"main\"><a href=\"?t=The+Osugol&amp;my=2005&amp;mid=%7Btmdb-2316%7D&amp;mt=Series\"><strong>")
    }

    @Test
    fun shouldNotShowThePostersOfMoreThanThreeResults() {
        val items = (1..4).map { MediaItem("Daca $it", null, 2021, MediaType.Movie, "{tmdb-$it}").apply { posterUrl = "https://image.tmdb.org/t/p/w185/$it.jpg" } }

        assertThat(search(items)).doesNotContain("<img")
    }

    @Test
    fun shouldNotShowAPosterOfAnotherHost() {
        val item = MediaItem("Daca", null, 2021, MediaType.Movie, "{tmdb-1}").apply { posterUrl = "https://example.com/poster.jpg" }

        assertThat(search(listOf(item))).doesNotContain("<img")
    }

    @Test
    fun shouldOfferTheSeasonsOfASeries() {
        val html = search(listOf(dark, daca), mapOf(dark to 3))

        assertThat(html).contains("<a href=\"https://thetvdb.com/dereferrer/series/334824\" target=\"_blank\" rel=\"noopener noreferrer\">TVDB</a></div><div><a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\" class=\"chip\">All seasons</a><a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=1\" class=\"chip\">S1</a><a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=2\" class=\"chip\">S2</a><a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=3\" class=\"chip\">S3</a></div>")
        assertThat(html).doesNotContain("s=4")
        // the title itself searches the whole series, movies have no seasons
        assertThat(html).contains("<a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\"><strong>Dobi (2017)</strong></a><div class=\"meta\">Series · {tvdb-334824} · ")
        assertThat(html.substringAfter("Daca").substringBefore("<br>")).doesNotContain(">S1<")
    }

    @Test
    fun shouldOfferAllSeasonsOfASeriesWithMoreThanTenSeasons() {
        val html = search(listOf(dark), mapOf(dark to 17))

        (1..17).forEach { season -> assertThat(html).contains("<a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=$season\" class=\"chip\">S$season</a>") }
        assertThat(html).doesNotContain("s=18")
    }

    @Test
    fun shouldSearchTheTorrentsOfASeasonHigherThanTen() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents("Dobi S11") } returns emptyList()

        searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 11)

        verify(exactly = 1) { torrentSearchEngineService.searchTorrents("Dobi S11") }
    }

    @Test
    fun shouldNotOfferSeasonsIfTheNumberIsNotKnown() {
        val html = search(listOf(dark), mapOf(dark to null))

        assertThat(html).doesNotContain(">S1<")
    }

    @Test
    fun shouldEscapeTitlesAndLinks() {
        val evil = MediaItem("<script>alert(1)</script>", year = 2000, type = MediaType.Series, id = "{tmdb-1}\"onmouseover=\"x")

        val html = search(listOf(evil), mapOf(evil to 2))

        assertThat(html).doesNotContain("<script>")
        assertThat(html).doesNotContain("\"onmouseover=\"")
    }

    @Test
    fun shouldSearchTheTorrentsOfASeasonWithTheSeasonInTheSearchString() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents("Dobi S02") } returns emptyList()

        searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2)

        // the search engines search for the season, the page shows what of it the queue would take
        verify(exactly = 1) { torrentSearchEngineService.searchTorrents("Dobi S02") }
    }

    private fun theSeasonSearchFinds(searchString: String, vararg names: String) {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents(searchString, any(), any()) } returns names.map { SearchHit(name = it) }
    }

    @Test
    fun shouldShowOnlyTheReleasesOfTheSelectedSeasonOfTheSeriesLikeTheQueue() {
        theSeasonSearchFinds("Dobi S02", "Dobi S02 1080p", "Dobi Fana S02 1080p", "Dobi S02E01 720p", "Dobi A Nice Tagline S02 WEB", "Dobi S03 1080p")
        every { mediaProxyService.seriesNames("{tvdb-334824}") } returns listOf("Dobi", "Dobi: A Nice Tagline")

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2)

        assertThat(html).contains("Dobi S02 1080p", "Dobi A Nice Tagline S02 WEB", "2 releases")
        assertThat(html).doesNotContain("Dobi Fana S02 1080p", "Dobi S02E01 720p", "Dobi S03 1080p")
        // the search without the filter shows them all
        assertThat(html).contains("<a href=\"?q=Dobi+S02&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\">Search without the filter (3 hidden, of single episodes or other series)</a>")
    }

    @Test
    fun shouldRecommendTheSmallestGoodEnoughPackOfASeason() {
        fun pack(name: String, gigabytes: Double) = SearchHit(name = name, sizeInMB = gigabytes * 1000, seeder = 3)
        every { torrentSearchEngineService.searchTorrents("Dobi S02", any(), any()) } returns
            listOf(pack("Dobi S02 1080p x265 large", 40.0), pack("Dobi S02 1080p x265 poor", 2.0), pack("Dobi S02 1080p x265 fits", 13.0))

        every { libraryIndex.findExistingFiles(any()) } returns emptyList()

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2)

        assertThat(html.substringBefore("Recommended")).contains("x265 fits").doesNotContain("large", "poor")
    }

    @Test
    fun shouldShowOnlyTheReleasesOfTheSelectedEpisode() {
        theSeasonSearchFinds("Dobi S03E02", "Dobi S03E02 1080p", "Dobi S03E03 1080p", "Dobi S03 1080p")

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3, null, 2)

        assertThat(html).contains("Dobi S03E02 1080p", "Search without the filter (2 hidden, of other episodes or series)")
        assertThat(html).doesNotContain("Dobi S03E03 1080p", "Dobi S03 1080p")
    }

    @Test
    fun shouldTellWhatIsHiddenIfNothingOfTheSeasonIsLeft() {
        theSeasonSearchFinds("Dobi S02", "Dobi Fana S02 1080p")
        every { mediaProxyService.seriesNames("{tvdb-334824}") } returns emptyList()

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2)

        assertThat(html).contains("No releases found", "Search without the filter (1 hidden, of single episodes or other series)", "TMDB/TVDB couldn't tell the names of the series")
    }

    @Test
    fun shouldNotFilterTheReleasesOfASearchStringOrOfTheWholeSeries() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns listOf(SearchHit(name = "Dobi Fana S02 1080p"))

        assertThat(searchController.queryPage(null, null, null, "Dobi S02", "{tvdb-334824}", "Series", null)).contains("Dobi Fana S02 1080p")
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", null)).contains("Dobi Fana S02 1080p")
    }

    @Test
    fun shouldOfferTheSearchWithoutTheFilterEvenIfNothingIsHidden() {
        theSeasonSearchFinds("Dobi S02", "Dobi S02 1080p")

        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2))
            .contains("<a href=\"?q=Dobi+S02&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\">Search without the filter</a>")
    }

    @Test
    fun shouldSearchTheWholeSeriesWithoutASeason() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents("Dobi") } returns emptyList()

        searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", null)

        verify(exactly = 1) { torrentSearchEngineService.searchTorrents("Dobi") }
    }

    @Test
    fun shouldSearchForTheSeasonWhenSearchingAgainDespiteExistingFiles() {
        every { libraryIndex.findExistingFiles(any()) } returns listOf("remote:Series-Shows/D/Dobi/Season 3/Dobi.S03E01.mkv")

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3)

        assertThat(html).contains("?q=Dobi+S03&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\"")
    }

    @Test
    fun shouldOnlyCountTheFilesOfTheSelectedSeasonAndEpisode() {
        // other seasons of the show are no reason to ask, like in the queue; only the id is looked for
        every { libraryIndex.findExistingFiles(listOf("{tvdb-334824}")) } returns listOf(
            "remote:Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mkv",
            "remote:Series-Shows/D/Dobi {tvdb-334824}/Season 3/Dobi.S03E01.mkv",
        )
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns emptyList()

        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2)).doesNotContain("Already in the library")
        verify { torrentSearchEngineService.searchTorrents("Dobi S02", any(), any()) }
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3, null, 2)).doesNotContain("Already in the library")
        verify { torrentSearchEngineService.searchTorrents("Dobi S03E02", any(), any()) }
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3)).contains("Already in the library", "Season 3/Dobi.S03E01.mkv")
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3, null, 1)).contains("Already in the library")
    }

    @Test
    fun shouldOfferTheSearchStringToChangeWithTheResults() {
        every { torrentSearchEngineService.searchTorrents("Dobi \"S03\"") } returns emptyList()

        val html = searchController.queryPage(null, null, null, "Dobi \"S03\"", "{tvdb-334824}", "Series", null)

        assertThat(html).contains("<form action=\"./query\" method=\"get\" role=\"search\">", "name=\"q\" id=\"q\" value=\"Dobi &quot;S03&quot;\"", "name=\"mid\" value=\"{tvdb-334824}\"", "name=\"mt\" value=\"Series\"")
    }

    @Test
    fun shouldOfferAdminsToBlockAResultAsAFakeAndGoBackToTheSameSearch() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        every { torrentSearchEngineService.searchTorrents("Dobi S02", any(), any()) } returns
                listOf(SearchHit(name = "Dobi S02 1080p", magnetUri = "magnet:?xt=urn:btih:$hash"))
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))
        val user = UsernamePasswordAuthenticationToken("user", null, listOf(SimpleGrantedAuthority("ROLE_USER")))
        try {
            SecurityContextHolder.getContext().authentication = admin
            val html = searchController.queryPage(null, null, null, "Dobi S02", "{tvdb-334824}", "Series", null, message = "blocked x as a fake")

            assertThat(html).contains(
                "action=\"./admin/blockFakeRelease\"", "name=\"uri\" value=\"$hash\"", "name=\"name\" value=\"Dobi S02 1080p\"",
                "name=\"search\" value=\"q=Dobi+S02&amp;mid=%7Btvdb-334824%7D&amp;mt=Series\"", "Block as fake", "blocked x as a fake",
            )
            SecurityContextHolder.getContext().authentication = user
            assertThat(searchController.queryPage(null, null, null, "Dobi S02", "{tvdb-334824}", "Series", null)).doesNotContain("blockFakeRelease")
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun shouldServeTheDirectDownloadFormOnItsOwnPage() {
        assertThat(searchController.direct()).contains("action=\"./download\"", "name=\"dd\"")
    }

    @Test
    fun shouldBuildTheDatabasePageOfATitle() {
        assertThat(MediaItem("A", type = MediaType.Movie, id = "{TMDB-12}").databaseUrl()).isEqualTo("https://www.themoviedb.org/movie/12")
        assertThat(MediaItem("A", type = MediaType.Series, id = "{tmdb-12}").databaseUrl()).isEqualTo("https://www.themoviedb.org/tv/12")
        assertThat(MediaItem("A", type = MediaType.Series, id = "{tvdb-34}").databaseUrl()).isEqualTo("https://thetvdb.com/dereferrer/series/34")
        assertThat(MediaItem("A", type = MediaType.Series, id = "custom").databaseUrl()).isNull()
        assertThat(MediaItem("A", type = MediaType.Series).databaseUrl()).isNull()
    }

    @Test
    fun shouldLinkASeriesWithItsYearToRateTheReleases() {
        val html = search(listOf(dark, daca))

        // a movie has its year in the search, a series only rates by it
        assertThat(html).contains("?t=Dobi&amp;my=2017&amp;mid=", "?t=Daca&amp;y=2021&amp;mid=")
        assertThat(html).doesNotContain("my=2021")
    }

    @Test
    fun shouldRateByTheYearOfTheSelectedSeriesWithoutSearchingForIt() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents("Dobi S03", null, 2017) } returns emptyList()

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3, 2017)

        verify(exactly = 1) { torrentSearchEngineService.searchTorrents("Dobi S03", null, 2017) }
        assertThat(html).contains("name=\"my\" value=\"2017\"")
    }

    @Test
    fun shouldKeepTheYearWhenSearchingAgainDespiteExistingFiles() {
        every { libraryIndex.findExistingFiles(any()) } returns listOf("remote:Series-Shows/D/Dobi/Season 1/Dobi.S01E01.mkv")

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", null, 2017)

        assertThat(html).contains("?q=Dobi&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;my=2017\"")
    }

    @Test
    fun shouldFindTheSeriesOfASearchWithSeasonAndEpisode() {
        every { mediaProxyService.searchWithTrailingYear("Dobi") } returns listOf(daca, dark)
        every { mediaProxyService.seasonCountOf(any()) } returns 6

        val html = searchController.queryPage("Dobi S05E11", null, null, null, null, null, null)

        assertThat(html).contains("<a href=\"?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=5&amp;e=11\"><strong>Dobi (2017) S05E11</strong></a>")
        // movies have no season
        assertThat(html).doesNotContain("Daca")
    }

    @Test
    fun shouldSearchTheSeasonOnlyIfThereIsNoEpisode() {
        every { mediaProxyService.searchWithTrailingYear("Dobi") } returns listOf(dark)
        every { mediaProxyService.seasonCountOf(any()) } returns 6

        val html = searchController.queryPage("Dobi S05", null, null, null, null, null, null)

        assertThat(html).contains("?t=Dobi&amp;my=2017&amp;mid=%7Btvdb-334824%7D&amp;mt=Series&amp;s=5\"><strong>Dobi (2017) S05</strong></a>")
    }

    @Test
    fun shouldSearchTheTitleAsTypedIfNoSeriesIsFoundForTheSeasonSearch() {
        every { mediaProxyService.searchWithTrailingYear("Dobi S05E11") } returns listOf(daca)
        every { mediaProxyService.searchWithTrailingYear("Dobi") } returns listOf(daca)
        every { mediaProxyService.seasonCountOf(any()) } returns null

        val html = searchController.queryPage("Dobi S05E11", null, null, null, null, null, null)

        assertThat(html).contains("Daca")
        assertThat(html).doesNotContain("&s=5")
    }

    @Test
    fun shouldSearchTheTorrentsOfAnEpisode() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents("Dobi S05E11", null, 2017) } returns emptyList()

        searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 5, 2017, 11)

        verify(exactly = 1) { torrentSearchEngineService.searchTorrents("Dobi S05E11", null, 2017) }
    }

    @Test
    fun shouldOfferToSubscribeOnThePageOfASeason() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns emptyList()

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2, 2017)

        // a link to the page which asks first, it doesn't subscribe itself
        assertThat(html).contains("<a href=\"./subscribe?t=Dobi&amp;y=2017&amp;mid=%7Btvdb-334824%7D&amp;s=2\">🔔 Subscribe to S02</a>")
    }

    @Test
    fun shouldOfferToSubscribeOnThePageOfASeasonWithFilesInTheLibrary() {
        every { libraryIndex.findExistingFiles(any()) } returns listOf("remote:Series-Shows/D/Dobi {tvdb-334824}/Season 3/Dobi.S03E01.mkv")

        val html = searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 3)

        assertThat(html).contains("Already in the library", "./subscribe?t=Dobi&amp;mid=%7Btvdb-334824%7D&amp;s=3")
    }

    @Test
    fun shouldOfferToSubscribeOnlyToASeasonOfASeries() {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns emptyList()

        // the whole series, an episode, a movie, a series without its id
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", null)).doesNotContain("Subscribe")
        assertThat(searchController.queryPage(null, "Dobi", null, null, "{tvdb-334824}", "Series", 2, null, 3)).doesNotContain("Subscribe")
        assertThat(searchController.queryPage(null, "Daca", 2021, null, "{tmdb-438631}", "Movie", null)).doesNotContain("Subscribe")
        assertThat(searchController.queryPage(null, "Dobi", null, null, null, "Series", 2)).doesNotContain("Subscribe")
        // nor on the list of titles
        assertThat(search(listOf(dark), mapOf(dark to 3))).doesNotContain("Subscribe")
    }

    @Test
    fun shouldNotRecommendAnIncompleteSeasonPack() {
        val files = (1..5).map { "Dobi S04/Dobi.S04E%02d.mkv".format(it) }
        val incomplete = SearchHit("Kn", name = "Dobi S04 720p", fileNames = files)
        val complete = SearchHit("Kn", name = "Dobi S04 1080p", fileNames = files + "Dobi S04/Dobi.S04E06.mkv")
        val aired = mapOf(4 to (1..6).toList())

        assertThat(SearchController.missingEpisodesOf(incomplete, aired)).containsExactly(6)
        assertThat(SearchController.missingEpisodesOf(complete, aired)).isEmpty()
        // an episode is no season pack
        assertThat(SearchController.missingEpisodesOf(SearchHit("Kn", name = "Dobi S04E01", fileNames = files), aired)).isNull()
        assertThat(SearchController.recommendedIndex(listOf(incomplete, complete), null, aired)).isEqualTo(1)
        assertThat(SearchController.recommendedIndex(listOf(incomplete, complete), null)).isEqualTo(0)
    }

    // ---- the Mediatheken

    private val file = "https://nrodlzdf-a.akamaihd.net/%s_p37v17.mp4"

    /** The page of a search which finds [torrents] and [result], the position of each name in it tells the order. */
    private fun pageWithMediathek(
        torrents: List<SearchHit>, result: MediathekSearch.Result, type: MediaType, title: String?, searchString: String?, season: Int? = null, year: Int? = 2010,
    ): String {
        val mediathek = mockk<MediathekSearch> { every { search(any(), any(), any(), any(), any(), any()) } returns result }
        every { torrentSearchEngineService.searchTorrents(any(), any(), any()) } returns torrents
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns MediaItem("Kolu Pabi", "Kolu Pabi", year, type, "{tvdb-5}")
        every { mediaProxyService.seriesNames(any()) } returns emptyList()
        every { mediaProxyService.airedEpisodes(any()) } returns null
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any(), any(), any()) } returns emptyList()
        return SearchController(
            torrentSearchEngineService, mediaProxyService, libraryIndex, mockk<TransferCommands>(), mockk<QueueService>(), mockk<DownloadMonitor>(),
            mediathekSearch = mediathek,
        ).queryPage(null, title, null, searchString, "{tvdb-5}", type.name, season, year)
    }

    private fun torrent(name: String, sizeInMB: Double, cached: Boolean, search: String) = TorrentRating.evaluateRating(
        SearchHit(name = name, sizeInMB = sizeInMB, seeder = 50, leecher = 5, magnetUri = "magnet:?xt=urn:btih:" + "%040x".format(name.hashCode()), cached = if (cached) listOf("Premiumize") else emptyList()),
        search, mediaYear = 2010,
    )

    private fun assertOrder(html: String, vararg names: String) {
        assertThat(html).contains(*names)
        assertThat(names.map { html.indexOf(">$it<") }).isSorted().doesNotContain(-1)
    }

    @Test
    fun shouldSortTheMediathekLikeCachedTorrents() {
        val search = "Kolu Pabi 2010"
        val torrents = listOf(
            torrent("Kolu.Pabi.2010.2160p.WEB.x265", 14000.0, cached = true, search), torrent("Kolu.Pabi.2010.720p.WEB.x264", 900.0, cached = true, search),
            torrent("Kolu.Pabi.2010.1080p.BluRay.x264", 9000.0, cached = false, search),
        )
        val hit = MediathekSearch.Hit(MediathekEntry("ZDF", "Der Kolu", file.format("a"), sizeInMB = 4000.0))
        val html = pageWithMediathek(torrents, MediathekSearch.Result(listOf(hit), names = listOf("Kolu Pabi", "Der Kolu")), MediaType.Movie, null, search)

        assertThat(html).contains("4 releases", "⚡ Mediathek", "✅ trusted")
        assertOrder(html, "Kolu.Pabi.2010.2160p.WEB.x265", "Der Kolu", "Kolu.Pabi.2010.720p.WEB.x264", "Kolu.Pabi.2010.1080p.BluRay.x264")
        assertThat(html.split("Recommended")).hasSize(2)
    }

    @Test
    fun shouldSortADubbedVersionAfterTheCachedOnesAndOnlyRecommendItAlone() {
        val search = "Kolu Pabi 2010"
        val small = torrent("Kolu.Pabi.2010.720p.WEB.x264", 900.0, cached = true, search)
        val notCached = torrent("Kolu.Pabi.2010.1080p.BluRay.x264", 9000.0, cached = false, search)
        val dubbed = MediathekSearch.Result(
            listOf(MediathekSearch.Hit(MediathekEntry("ZDF", "Der Kolu", file.format("a"), sizeInMB = 4000.0), isDubbed = true)), names = listOf("Kolu Pabi"),
        )
        fun page(vararg torrents: SearchHit) = pageWithMediathek(torrents.toList(), dubbed, MediaType.Movie, null, search)
        fun recommended(html: String) = html.substringBefore("Recommended").substringAfterLast("<strong>").substringBefore("<")

        val html = page(small, notCached)
        assertOrder(html, "Kolu.Pabi.2010.720p.WEB.x264", "Der Kolu", "Kolu.Pabi.2010.1080p.BluRay.x264")
        assertThat(recommended(html)).isEqualTo("Kolu.Pabi.2010.720p.WEB.x264")
        val withoutCached = page(notCached)
        assertOrder(withoutCached, "Der Kolu", "Kolu.Pabi.2010.1080p.BluRay.x264")
        assertThat(recommended(withoutCached)).isEqualTo("Kolu.Pabi.2010.1080p.BluRay.x264")
        assertThat(recommended(page())).isEqualTo("Der Kolu")
        // the name of a torrent doesn't count
        assertThat(small.copy(name = "Kolu.Pabi.2010.dub-de").isDubbed).isFalse()
    }

    @Test
    fun shouldRateTheMediathekByTheNameWhichWasSearchedAndNeverAsTooSmall() {
        val search = "Der Kolu 2010"
        val hit = MediathekSearch.Hit(MediathekEntry("ZDF", "Der Kolu", file.format("a"), sizeInMB = 300.0))
        val result = MediathekSearch.Result(listOf(hit), names = listOf("Kolu Pabi", "Der Kolu"))
        val rated = MediathekHits(result, "Kolu Pabi", "{tmdb-1}", MediaType.Movie, 2010, search).rated.single()

        assertThat(rated.name).isEqualTo("Der.Kolu.2010.German.1080p.WEB")
        assertThat(rated.debugRating).doesNotContain("🪶")
        assertThat(pageWithMediathek(emptyList(), result, MediaType.Movie, null, search)).contains("1 releases", "Recommended").doesNotContain("Far too small")
    }

    @Test
    fun shouldShowTheEpisodesOfTheMediathekAfterTheSeasonPacksAndTheUncertainOnesLast() {
        val search = "Kolu Pabi S02"
        fun hit(name: String, episode: Int?) =
            MediathekSearch.Hit(MediathekEntry("ZDF", name, file.format(name), sizeInMB = 1000.0), episode?.let { EpisodeTitle(2, it, listOf(name)) })
        val result = MediathekSearch.Result(listOf(hit("Unklar", null), hit("Daca", 3)), listOf(EpisodeTitle(2, 3, listOf("Daca"))), names = listOf("Kolu Pabi"))
        val html = pageWithMediathek(listOf(torrent("Kolu.Pabi.S02.1080p.WEB.x264", 9000.0, cached = false, search)), result, MediaType.Series, "Kolu Pabi", null, season = 2)

        assertOrder(html, "Kolu.Pabi.S02.1080p.WEB.x264", "S02E03 Daca", "Unklar")
        assertThat(html).contains("3 releases", "id=\"mediathekEpisodes\"", "Not sure which episode")
    }
}

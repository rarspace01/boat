package boat.jobs

import boat.core.BoatSettings
import boat.library.LibraryIndex
import io.mockk.spyk
import boat.library.CloudService
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaProxyService.ExactMatch
import boat.media.MediaType
import boat.queue.QueueService
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.download.DriveUploader
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.download.TransferSync
import boat.queue.QueueProcessor
import boat.download.TransferCleanup
import boat.download.QueuedTorrentResult
import boat.core.ConfigurationService
import boat.transfer.TransferService
import boat.search.SearchHit
import boat.hoster.HosterTransfer
import boat.search.TorrentSearchEngineService
import boat.search.TorrentSearchEngineService.SearchResult
import boat.core.HttpHelper
import io.mockk.every
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test


internal class DownloadMonitorTest {
    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val hosters: HosterGateway = mockk(relaxed = true)
    private val commands: TransferCommands = mockk(relaxed = true)
    private val transferSync: TransferSync = mockk(relaxed = true)
    private val driveUploader: DriveUploader = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(mockk(relaxed = true), BoatSettings { null }))
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val shutdownService: boat.jobs.ShutdownService = mockk(relaxed = true)

    private lateinit var downloadMonitor: DownloadMonitor

    private fun found(torrents: List<SearchHit>) = SearchResult(torrents, couldSearch = true)

    @BeforeEach
    fun setUp() {
        every { mediaProxyService.seriesImdbIdOf(any(), any()) } returns null
        every { mediaProxyService.lookUpExactMatch(any(), any()) } returns ExactMatch(null)
        every { mediaProxyService.seriesNames(any()) } returns listOf("Dobi")
        every { torrentSearchEngineService.search(any(), any()) } returns found(emptyList())
        every { torrentSearchEngineService.searchOnly(any(), any(), any(), any()) } returns found(emptyList())
        downloadMonitor = DownloadMonitor(
            torrentSearchEngineService, cloudService, libraryIndex, configurationService, httpHelper, shutdownService,
            QueueProcessor(torrentSearchEngineService, libraryIndex, queueService, transferService, mediaProxyService, hosters, commands),
            TransferCleanup(transferService, hosters, mockk(relaxed = true)), transferSync, driveUploader, mockk(relaxed = true),
        )
        every { cloudService.isTargetFolderReady } returns true
        every { configurationService.isSearchMode() } returns true
        every { hosters.hosterTransfers } returns emptyList()
        every { hosters.getRemainingTrafficInMB() } returns 200_000.0
        every { hosters.freeActiveSlots(any()) } returns 10
        every { commands.addQueuedTorrentToTransfer(any(), any(), any()) } returns QueuedTorrentResult.NothingDownloadable
    }

    @Test
    fun shouldSendATransferOfTheQueueToItsHosterRightAway() {
        every { queueService.getQueue() } returns listOf(MediaItem("Dobi", id = "tmdb-1", type = MediaType.Movie, year = 2010))
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any(), any()) } returns
            QueuedTorrentResult.Added(SearchHit(source = "test", name = "Dobi 2010"), "Premiumize")

        downloadMonitor.checkForQueueEntries()

        verify(timeout = 5_000, exactly = 1) { transferSync.addTransfersToDownloadQueue() }
    }

    @Test
    fun shouldNotAskTheHosterIfTheQueueIsEmpty() {
        every { queueService.getQueue() } returns emptyList()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { hosters.hosterTransfers }
        verify(exactly = 0) { hosters.freeActiveSlots(any()) }
        verify(exactly = 0) { hosters.getRemainingTrafficInMB() }
    }

    @Test
    fun shouldNotPickTheSameQueueEntryWhileItIsStillSearched() {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val searching = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } answers {
            searching.countDown()
            release.await()
            found(emptyList())
        }

        val first = Thread { downloadMonitor.checkForQueueEntries() }.apply { start() }
        searching.await()
        downloadMonitor.checkForQueueEntries()
        release.countDown()
        first.join()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldSearchMovieAndIncludeYearAndRemoteMediaId() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        val resolvedMedia = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val torrent = SearchHit("Arapef 2009 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(resolvedMedia)
        every { libraryIndex.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldTakeOnlyReleasesWhichNameTheMovie() {
        val queueItem = MediaItem(title = "Dobi Fana", originalTitle = "Kevu Pabi", year = 2026, type = MediaType.Movie, id = "{tmdb-1}")
        val scattered = SearchHit(name = "My Dobi Friends Secret Fanatic 2026 720p")
        val named = SearchHit(name = "Dobi.Fana.2026.1080p")
        val original = SearchHit(name = "Kevu Pabi 2026 1080p")
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.search("Dobi Fana 2026") } returns found(listOf(scattered, named, original))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(named, original), "{tmdb-1}", MediaType.Movie) }
    }

    @Test
    fun shouldSearchSeriesWithoutYearAndIncludeRemoteMediaId() {
        val queueItem = MediaItem(title = "Bacozami Bap: Season 1", year = 2008)
        val resolvedMedia = MediaItem(title = "Bacozami Bap: Season 1", year = 2008, type = MediaType.Series, id = "{tvdb-81189}")
        val torrent = SearchHit("Bacozami Bap S01 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Bacozami Bap: Season 1", 2008) } returns ExactMatch(resolvedMedia)
        every { libraryIndex.findExistingFiles(listOf("Bacozami Bap Season 1", "{tvdb-81189}")) } returns emptyList()
        every { torrentSearchEngineService.search("Bacozami Bap Season 1") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Bacozami Bap Season 1") }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tvdb-81189}", MediaType.Series) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldSkipDownloadIfFilesAlreadyExistByRemoteMediaId() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        val resolvedMedia = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(resolvedMedia)
        every { libraryIndex.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns listOf("Arapef (2009) {tmdb-19995}.mkv")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
        verify(exactly = 0) { commands.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    private val inTheLibrary = MediaItem(title = "Kevu", year = 2011, type = MediaType.Movie, id = "{tmdb-1}")
    private val alsoInTheLibrary = MediaItem(title = "Fana", year = 2012, type = MediaType.Movie, id = "{tmdb-2}")
    private val missing = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
    private val alsoMissing = MediaItem(title = "Bogabo", year = 2015, type = MediaType.Movie, id = "{tmdb-3}")

    private fun libraryHas(vararg items: MediaItem) {
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        items.forEach { every { libraryIndex.findExistingFiles(listOf(it.title, it.id!!)) } returns listOf("${it.title} ${it.id}.mkv") }
    }

    @Test
    fun shouldTakeTheNextEntryInTheSamePassIfTheLibraryHasTheFirst() {
        val torrent = SearchHit("Arapef 2009 1080p")
        every { queueService.getQueue() } returns listOf(inTheLibrary, alsoInTheLibrary, missing)
        libraryHas(inTheLibrary, alsoInTheLibrary)
        every { torrentSearchEngineService.search("Arapef 2009", any()) } returns found(listOf(torrent))
        every { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie, null) } returns
                QueuedTorrentResult.Added(torrent, "Premiumize")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(inTheLibrary) }
        verify(exactly = 1) { queueService.remove(alsoInTheLibrary) }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie, null) }
        verify(exactly = 1) { queueService.remove(missing) }
        verify(exactly = 1) { torrentSearchEngineService.search(any(), any()) }
    }

    @Test
    fun shouldSearchOnlyOneEntryPerPass() {
        every { queueService.getQueue() } returns listOf(missing, alsoMissing)
        libraryHas()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009", any()) }
        verify(exactly = 0) { torrentSearchEngineService.search("Bogabo 2015", any()) }
        verify(exactly = 0) { queueService.remove(alsoMissing) }
    }

    @Test
    fun shouldNotTakeTheNextEntryAfterOneWasAdded() {
        val torrent = SearchHit("Arapef 2009 1080p")
        every { queueService.getQueue() } returns listOf(missing, inTheLibrary)
        libraryHas(inTheLibrary)
        every { torrentSearchEngineService.search("Arapef 2009", any()) } returns found(listOf(torrent))
        every { commands.addQueuedTorrentToTransfer(any(), any(), any(), any()) } returns QueuedTorrentResult.Added(torrent, "Premiumize")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(missing) }
        verify(exactly = 0) { queueService.remove(inTheLibrary) }
    }

    @Test
    fun shouldNotTakeTheNextEntryAfterOneWasDeferred() {
        every { queueService.getQueue() } returns listOf(missing, inTheLibrary)
        libraryHas(inTheLibrary)
        every { torrentSearchEngineService.search("Arapef 2009", any()) } returns SearchResult(emptyList(), couldSearch = false)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.remove(missing) }
        verify(exactly = 0) { queueService.remove(inTheLibrary) }
    }

    @Test
    fun shouldSkipADeferredEntryAndTheEntriesTheLibraryHasInOnePass() {
        every { queueService.getQueue() } returns listOf(missing, inTheLibrary, alsoMissing)
        libraryHas(inTheLibrary)
        every { torrentSearchEngineService.search("Arapef 2009", any()) } returns SearchResult(emptyList(), couldSearch = false)

        // the first pass ends with the deferred entry
        downloadMonitor.checkForQueueEntries()
        verify(exactly = 0) { queueService.remove(inTheLibrary) }

        // the next one passes it by, the one the library has doesn't use up the pass
        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009", any()) }
        verify(exactly = 1) { torrentSearchEngineService.search("Bogabo 2015", any()) }
        verify(exactly = 1) { queueService.remove(inTheLibrary) }
    }

    @Test
    fun shouldTakeTheNextEntryInTheSamePassIfThereIsNoSuchTitle() {
        val unknown = MediaItem(title = "Zuvoka Tem", year = 1999)
        every { queueService.getQueue() } returns listOf(unknown, missing)
        libraryHas()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(unknown) }
        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009", any()) }
    }

    @Test
    fun shouldEmptyAQueueTheLibraryHasCompletelyInOnePass() {
        every { queueService.getQueue() } returns listOf(inTheLibrary, alsoInTheLibrary)
        libraryHas(inTheLibrary, alsoInTheLibrary)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(inTheLibrary) }
        verify(exactly = 1) { queueService.remove(alsoInTheLibrary) }
        verify(exactly = 0) { torrentSearchEngineService.search(any(), any()) }
    }

    @Test
    fun shouldUseAlreadyMatchedQueueItemWithoutSearchingTheMediaProxy() {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val torrent = SearchHit("Arapef 2009 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { mediaProxyService.lookUpExactMatch(any(), any()) }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldTakeOnlyTheQueuedSeasonEvenIfOtherSeasonsExist() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        val season = SearchHit(name = "Dobi S02 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns
                found(listOf(SearchHit(name = "Dobi S01-S02"), SearchHit(name = "Dobi S02E01"), season))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(season), "{tvdb-1}", MediaType.Series, 2) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldQueueTheAiredEpisodesOfASeasonWithoutPack() {
        val wholeSeason = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        every { queueService.getQueue() } returns listOf(wholeSeason)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns emptyList()
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns found(listOf(SearchHit(name = "Dobi S02E01")))
        every { mediaProxyService.airedEpisodes("{tvdb-1}", any()) } returns setOf(1 to 1, 2 to 3, 2 to 1, 2 to 2, 3 to 1)
        every { commands.addQueuedTorrentToTransfer(any(), "{tvdb-1}", MediaType.Series, 2) } returns QueuedTorrentResult.NothingDownloadable
        val queued = slot<List<MediaItem>>()
        every { queueService.addAll(capture(queued)) } returns Unit

        downloadMonitor.checkForQueueEntries()

        assertThat(queued.captured).containsExactly(wholeSeason.copy(episode = 1), wholeSeason.copy(episode = 2), wholeSeason.copy(episode = 3))
        verify(exactly = 1) { queueService.remove(wholeSeason) }
        verify(exactly = 1) { torrentSearchEngineService.search(any(), any()) }
    }

    @Test
    fun shouldRemoveASeasonWithoutPackIfItsEpisodesAreNotKnown() {
        val wholeSeason = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        every { queueService.getQueue() } returns listOf(wholeSeason)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns emptyList()
        every { mediaProxyService.airedEpisodes("{tvdb-1}", any()) } throws IllegalStateException("TVDB is down")
        every { commands.addQueuedTorrentToTransfer(any(), "{tvdb-1}", MediaType.Series, 2) } returns QueuedTorrentResult.NothingDownloadable

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.addAll(any()) }
        verify(exactly = 1) { queueService.remove(wholeSeason) }
    }

    @Test
    fun shouldRemoveTheQueuedEpisodesOfTheSeasonWhenItsPackIsAdded() {
        val wholeSeason = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        val episode = wholeSeason.copy(episode = 4)
        val otherSeason = wholeSeason.copy(season = 3, episode = 1)
        val pack = SearchHit(name = "Dobi S02 1080p")
        every { queueService.getQueue() } returns listOf(wholeSeason, episode, otherSeason)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns emptyList()
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns found(listOf(pack))
        every { commands.addQueuedTorrentToTransfer(listOf(pack), "{tvdb-1}", MediaType.Series, 2) } returns
                QueuedTorrentResult.Added(pack, "Premiumize")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(wholeSeason) }
        verify(exactly = 1) { queueService.remove(episode) }
        verify(exactly = 0) { queueService.remove(otherSeason) }
        verify(exactly = 0) { mediaProxyService.airedEpisodes(any(), any()) }
    }

    @Test
    fun shouldTakeOnlyTheQueuedEpisode() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2, episode = 3)
        val episode = SearchHit(name = "Dobi S02E03 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E01.mkv")
        every { torrentSearchEngineService.search("Dobi S02E03", any()) } returns
                found(listOf(SearchHit(name = "Dobi S02 1080p"), SearchHit(name = "Dobi S02E04"), episode))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(episode), "{tvdb-1}", MediaType.Series, 2) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    private val dobiEpisode = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 5, episode = 12)

    /** The queue has the episode, the library the one before, the search finds [hits]. */
    private fun searchingTheEpisodeFinds(vararg hits: SearchHit) {
        every { queueService.getQueue() } returns listOf(dobiEpisode)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 5/Dobi.S05E11.mkv")
        every { torrentSearchEngineService.search("Dobi S05E12", any()) } returns found(hits.toList())
    }

    /** The names TMDB/TVDB know the queued series under, none if they couldn't be asked. */
    private fun theSeriesIsKnownAs(vararg names: String) {
        every { mediaProxyService.seriesNames("{tvdb-1}") } returns names.toList()
    }

    @Test
    fun shouldNotTakeTheSameEpisodeOfASisterSeries() {
        // the search finds every name with the words of the title, the sister series too
        searchingTheEpisodeFinds(SearchHit(name = "Dobi Fana S05E12 DUBBED HDTV x264-GRP[site]"), SearchHit(name = "Dobi.Z.Kevu.S05E12.720p"))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(emptyList(), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldNotTakeASpinOffWhichTheDatabasesDoNotListAsASeries() {
        // a tagline and a spin-off look alike, only a name of the series tells it is one of its releases
        searchingTheEpisodeFinds(SearchHit(name = "Dobi A Nice Tagline 2022 S05E12 1080p"))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(emptyList(), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 0) { mediaProxyService.lookUpExactMatch("dobi a nice tagline", any()) }
    }

    @Test
    fun shouldTakeAnEpisodeWhoseLongerTitleIsANameOfTheSeries() {
        val tagline = SearchHit(name = "Dobi A Nice Tagline 2022 S05E12 1080p")
        searchingTheEpisodeFinds(tagline)
        theSeriesIsKnownAs("Dobi", "Dobi: A Nice Tagline")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(tagline), "{tvdb-1}", MediaType.Series, 5) }
    }

    @Test
    fun shouldTakeTheTitleAndTheKnownTaglineButNotASisterSeriesInTheirOrder() {
        val tagline = SearchHit(name = "Dobi.A.Nice.Tagline.S05E12.WEB-DL")
        val sister = SearchHit(name = "Dobi.Fana.S05E12.1080p")
        val plain = SearchHit(name = "Dobi.S05E12.720p.HDTV")
        val withTags = SearchHit(name = "[Group] Dobi (2019) DUBBED S05E12 [1080p]")
        searchingTheEpisodeFinds(tagline, sister, plain, SearchHit(name = "Dobi.S05E13"), withTags, SearchHit(name = "Kevu Dobi S05E12"))
        theSeriesIsKnownAs("Dobi", "Dobi A Nice Tagline")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(tagline, plain, withTags), "{tvdb-1}", MediaType.Series, 5) }
    }

    @Test
    fun shouldAskForTheNamesOfTheSeriesOnlyForALongerTitle() {
        searchingTheEpisodeFinds(SearchHit(name = "Dobi.S05E12.1080p"), SearchHit(name = "Dobi S05E12 720p"))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { mediaProxyService.seriesNames(any()) }
    }

    @Test
    fun shouldWaitIfTheNamesOfTheSeriesAreUnknown() {
        searchingTheEpisodeFinds(SearchHit(name = "Dobi.Fana.S05E12.1080p"))
        theSeriesIsKnownAs()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { commands.addQueuedTorrentToTransfer(any(), any(), any(), any()) }
        verify(exactly = 0) { queueService.remove(any()) }
    }

    @Test
    fun shouldNotWaitForTheNamesIfAReleaseOfTheTitleIsFound() {
        val plain = SearchHit(name = "Dobi.S05E12.720p")
        searchingTheEpisodeFinds(SearchHit(name = "Dobi.Fana.S05E12.1080p"), plain)
        theSeriesIsKnownAs()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(plain), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldNotTakeTheSeasonOfASisterSeriesButOneWithAKnownTagline() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        val tagline = SearchHit(name = "Dobi A Nice Tagline S02 Complete 1080p")
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns found(listOf(SearchHit(name = "Dobi.Fana.S02.1080p"), tagline))
        theSeriesIsKnownAs("Dobi", "Dobi A Nice Tagline")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(tagline), "{tvdb-1}", MediaType.Series, 2) }
    }

    private val packTarget = "Dobi S05"

    /** What the hosters take, for the queued season 5 of Dobi: [taken] is added, nothing else. */
    private fun theHostersTake(taken: SearchHit?) {
        every { commands.addQueuedTorrentToTransfer(any(), "{tvdb-1}", MediaType.Series, 5) } answers {
            val torrents = firstArg<List<SearchHit>>()
            if (taken != null && taken in torrents) QueuedTorrentResult.Added(taken, "Premiumize") else QueuedTorrentResult.NothingDownloadable
        }
    }

    @Test
    fun shouldTakeTheSeasonPackIfTheEpisodeIsNotFound() {
        val pack = SearchHit(name = "Dobi S05 Complete 1080p")
        searchingTheEpisodeFinds()
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(SearchHit(name = "Dobi S05E01"), pack))
        theHostersTake(pack)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(emptyList(), "{tvdb-1}", MediaType.Series, 5) }
        // only the whole season, not an episode of it
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(pack), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldTakeTheSeasonPackIfNoFoundEpisodeIsDownloadable() {
        val episode = SearchHit(name = "Dobi.S05E12.720p")
        val pack = SearchHit(name = "Dobi.S05.1080p.WEB-DL")
        searchingTheEpisodeFinds(episode)
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(pack))
        // the episode has no seeders and isn't cached, the pack is
        theHostersTake(pack)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(episode), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(pack), "{tvdb-1}", MediaType.Series, 5) }
    }

    @Test
    fun shouldNotSearchTheSeasonPackIfTheEpisodeIsAdded() {
        val episode = SearchHit(name = "Dobi.S05E12.720p")
        searchingTheEpisodeFinds(episode)
        theHostersTake(episode)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(packTarget, any()) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldNotSearchTheSeasonPackIfTheEpisodeWaitsForTraffic() {
        searchingTheEpisodeFinds(SearchHit(name = "Dobi.S05E12.720p"))
        every { commands.addQueuedTorrentToTransfer(any(), "{tvdb-1}", MediaType.Series, 5) } returns QueuedTorrentResult.WaitsForTrafficOfCachedHoster

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(packTarget, any()) }
        verify(exactly = 0) { queueService.remove(any()) }
    }

    @Test
    fun shouldRemoveTheOtherQueuedEpisodesOfTheSeasonWhenThePackIsAdded() {
        val pack = SearchHit(name = "Dobi S05 1080p")
        val nextEpisode = dobiEpisode.copy(episode = 13)
        val otherSeason = dobiEpisode.copy(season = 6, episode = 1)
        val otherSeries = MediaItem(title = "Kevu", type = MediaType.Series, id = "{tvdb-9}", season = 5, episode = 13)
        val wholeSeason = dobiEpisode.copy(episode = null)
        searchingTheEpisodeFinds()
        every { queueService.getQueue() } returns listOf(dobiEpisode, nextEpisode, otherSeason, otherSeries, wholeSeason)
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(pack))
        theHostersTake(pack)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(dobiEpisode) }
        verify(exactly = 1) { queueService.remove(nextEpisode) }
        verify(exactly = 0) { queueService.remove(otherSeason) }
        verify(exactly = 0) { queueService.remove(otherSeries) }
        verify(exactly = 0) { queueService.remove(wholeSeason) }
    }

    @Test
    fun shouldNotRemoveTheOtherEpisodesIfNoPackIsAdded() {
        val nextEpisode = dobiEpisode.copy(episode = 13)
        searchingTheEpisodeFinds()
        every { queueService.getQueue() } returns listOf(dobiEpisode, nextEpisode)
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(SearchHit(name = "Dobi S05 1080p")))
        theHostersTake(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(dobiEpisode) }
        verify(exactly = 0) { queueService.remove(nextEpisode) }
    }

    private fun packFiles(name: String, season: Int, episodes: IntRange) = episodes.map { "$name/Dobi.S%02dE%02d.1080p.mkv".format(season, it) }

    @Test
    fun shouldNotTakeASeasonPackWhoseFilesDontHaveTheEpisode() {
        val incomplete = SearchHit(name = "Dobi S05 720p", fileNames = packFiles("Dobi S05 720p", 5, 1..5))
        val unknownFiles = SearchHit(name = "Dobi S05 1080p")
        searchingTheEpisodeFinds()
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(incomplete, unknownFiles))
        theHostersTake(unknownFiles)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(unknownFiles), "{tvdb-1}", MediaType.Series, 5) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldKeepTheQueuedEpisodesTheSeasonPackDoesntHave() {
        val pack = SearchHit(name = "Dobi S05 1080p", fileNames = packFiles("Dobi S05 1080p", 5, 1..12))
        val inThePack = dobiEpisode.copy(episode = 3)
        val notInThePack = dobiEpisode.copy(episode = 13)
        searchingTheEpisodeFinds()
        every { queueService.getQueue() } returns listOf(dobiEpisode, inThePack, notInThePack)
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(pack))
        theHostersTake(pack)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { queueService.remove(dobiEpisode) }
        verify(exactly = 1) { queueService.remove(inThePack) }
        verify(exactly = 0) { queueService.remove(notInThePack) }
    }

    @Test
    fun shouldLeaveOutAnIncompleteSeasonPackForAQueuedSeason() {
        val wholeSeason = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        val incomplete = SearchHit(name = "Dobi S02 720p", fileNames = packFiles("Dobi S02 720p", 2, 1..2))
        val complete = SearchHit(name = "Dobi S02 1080p", fileNames = packFiles("Dobi S02 1080p", 2, 1..3))
        val unknownFiles = SearchHit(name = "Dobi S02 2160p")
        every { queueService.getQueue() } returns listOf(wholeSeason)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns emptyList()
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns found(listOf(incomplete, complete, unknownFiles))
        every { mediaProxyService.airedEpisodes("{tvdb-1}", any()) } returns setOf(2 to 1, 2 to 2, 2 to 3, 3 to 1)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(complete, unknownFiles), "{tvdb-1}", MediaType.Series, 2) }
    }

    @Test
    fun shouldNotTakeTheSeasonPackOfASisterSeries() {
        val sister = SearchHit(name = "Dobi.Fana.S05.1080p")
        val pack = SearchHit(name = "Dobi.S05.720p")
        searchingTheEpisodeFinds()
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(sister, SearchHit(name = "Dobi S01-S05"), pack))
        theHostersTake(pack)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(pack), "{tvdb-1}", MediaType.Series, 5) }
    }

    @Test
    fun shouldWaitIfTheSeasonPackCannotBeSearched() {
        searchingTheEpisodeFinds()
        every { torrentSearchEngineService.search(packTarget, any()) } returns SearchResult(emptyList(), couldSearch = false)
        theHostersTake(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.remove(any()) }
    }

    @Test
    fun shouldWaitIfTheNamesOfTheSeriesAreUnknownForALongerTitleOfTheSeasonPack() {
        searchingTheEpisodeFinds()
        every { torrentSearchEngineService.search(packTarget, any()) } returns found(listOf(SearchHit(name = "Dobi.Fana.S05")))
        theSeriesIsKnownAs()
        theHostersTake(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.remove(any()) }
    }

    @Test
    fun shouldRemoveTheEpisodeIfNeitherItNorThePackIsFound() {
        searchingTheEpisodeFinds()
        theHostersTake(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search(packTarget, any()) }
        verify(exactly = 1) { queueService.remove(dobiEpisode) }
    }

    @Test
    fun shouldNotSearchAnotherPackForAQueuedSeason() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("{tvdb-1}")) } returns emptyList()
        every { commands.addQueuedTorrentToTransfer(any(), "{tvdb-1}", MediaType.Series, 2) } returns QueuedTorrentResult.NothingDownloadable

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Dobi S02", any()) }
        verify(exactly = 1) { torrentSearchEngineService.search(any(), any()) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldNotCheckTheTitleOfAMovie() {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val torrent = SearchHit("Arapef A Nice Tagline 2009 1080p")
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie) }
    }

    @Test
    fun shouldFallbackWhenMediaProxyReturnsNoResults() {
        val queueItem = MediaItem(title = "Custom Show!", year = 2021, id = "{custom-id}")
        val torrent = SearchHit("Custom Show 2021")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Custom Show!", 2021) } returns ExactMatch(null)
        every { libraryIndex.findExistingFiles(listOf("Custom Show", "{custom-id}")) } returns emptyList()
        every { torrentSearchEngineService.search("Custom Show 2021") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Custom Show 2021") }
        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{custom-id}", null) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldFallbackToFullNameWhenYearIsPartOfTheTitle() {
        val queueItem = MediaItem(title = "Space", year = 1999)
        val resolvedMedia = MediaItem(title = "Space: 1999", year = 1975, type = MediaType.Series, id = "{tvdb-77853}")
        val torrent = SearchHit("Space 1999 S01")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Space", 1999) } returns ExactMatch(resolvedMedia)
        every { torrentSearchEngineService.search("Space 1999") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { commands.addQueuedTorrentToTransfer(listOf(torrent), "{tvdb-77853}", MediaType.Series) }
    }

    private fun finishedTorrent(remoteId: String) =
        HosterTransfer("Premiumize", name = "Finished $remoteId", remoteId = remoteId, remoteTransferStatus = TransferStatus.READY_TO_BE_DOWNLOADED)

    private fun queueOneMovie(): MediaItem {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        every { queueService.getQueue() } returns listOf(queueItem)
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        return queueItem
    }

    @Test
    fun shouldLeaveOneActiveSlotFreeForTheSearch() {
        queueOneMovie()
        every { hosters.freeActiveSlots(any()) } returns QueueProcessor.SLOTS_LEFT_FREE

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }

        every { hosters.freeActiveSlots(any()) } returns QueueProcessor.SLOTS_LEFT_FREE + 1
        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
    }

    @Test
    fun shouldNotWaitForFinishedTorrentsWhichWaitForTheirUpload() {
        val queueItem = queueOneMovie()
        every { hosters.hosterTransfers } returns listOf(finishedTorrent("uploading"), finishedTorrent("waiting"))
        every { transferService.getAll() } returns listOf(
            Transfer(remoteId = "uploading", transferStatus = TransferStatus.UPLOADING_TO_DRIVE),
            Transfer(remoteId = "waiting", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
        )

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldTryToAddWhenTheSlotsOfTheHostersAreUnknown() {
        queueOneMovie()
        every { hosters.freeActiveSlots(any()) } returns null

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
    }

    @Test
    fun shouldWaitWithoutEnoughTraffic() {
        queueOneMovie()
        every { hosters.getRemainingTrafficInMB() } returns 1024.0

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
    }

    @Test
    fun shouldKeepAnEntryWhichWaitsForTheTrafficOfTheCachedHosterAndLetTheNextGoFirst() {
        val waiting = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val next = MediaItem(title = "Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        every { queueService.getQueue() } returns listOf(waiting, next)
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { commands.addQueuedTorrentToTransfer(any(), "{tmdb-19995}", any()) } returns QueuedTorrentResult.WaitsForTrafficOfCachedHoster

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.remove(waiting) }

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { torrentSearchEngineService.search("Daca 2021") }
        verify(exactly = 1) { queueService.remove(next) }
        verify(exactly = 0) { queueService.remove(waiting) }
    }

    @Test
    fun shouldDropAnEntryWithoutAMatchWithoutSearchingTorrents() {
        val queueItem = MediaItem(title = "</head>", type = MediaType.Other)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("</head>", null) } returns ExactMatch(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
        verify(exactly = 0) { commands.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldKeepAnEntryWhichCouldNotBeSearchedAndLetTheNextGoFirst() {
        val first = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val next = MediaItem(title = "Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        every { queueService.getQueue() } returns listOf(first, next)
        every { libraryIndex.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns SearchResult(emptyList(), couldSearch = false)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { commands.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 0) { queueService.remove(first) }

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { torrentSearchEngineService.search("Daca 2021") }
        verify(exactly = 1) { queueService.remove(next) }
        verify(exactly = 0) { queueService.remove(first) }
    }

    @Test
    fun shouldKeepAnUnmatchedEntryIfTheMediaDatabasesCouldNotBeAsked() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(null, complete = false)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any(), any()) }
        verify(exactly = 0) { queueService.remove(queueItem) }
    }

    private fun hosterTorrent(remoteId: String, status: TransferStatus) =
        HosterTransfer("Premiumize", name = "Torrent $remoteId", remoteId = remoteId, remoteTransferStatus = status)

    private fun daysAgo(days: Long) = java.time.Instant.now().minus(java.time.Duration.ofDays(days)).minusSeconds(60)

    @Test
    fun shouldStartNoUploadWhileARestartWaitsForTheRunningOne() {
        every { configurationService.isDownloadMode() } returns true
        every { shutdownService.isShuttingDown } returns true

        downloadMonitor.checkForDownloadableTorrents()
        verify(exactly = 0) { driveUploader.checkForDownloadableTorrentsAndDownload() }

        every { shutdownService.isShuttingDown } returns false
        downloadMonitor.checkForDownloadableTorrents()
        verify(exactly = 1) { driveUploader.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldDeleteAFailedUploadWithItsFilesAtTheHosterAfterAWeek() {
        every { configurationService.isDownloadMode() } returns true
        val failed = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED, updated = daysAgo(7))
        val recent = Transfer(source = "Premiumize", remoteId = "r2", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED, updated = daysAgo(1))
        val torrent1 = hosterTorrent("r1", TransferStatus.READY_TO_BE_DOWNLOADED)
        val torrent2 = hosterTorrent("r2", TransferStatus.READY_TO_BE_DOWNLOADED)
        every { transferService.getAll() } returns listOf(failed, recent)
        every { hosters.hosterTransfers } returns listOf(torrent1, torrent2)

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 1) { hosters.delete(torrent1) }
        verify(exactly = 1) { transferService.delete(failed) }
        verify(exactly = 0) { hosters.delete(torrent2) }
        verify(exactly = 0) { transferService.delete(recent) }
    }

    @Test
    fun shouldKeepATorrentInErrorWhoseTransferIsNotMarkedAsErrorYet() {
        every { configurationService.isDownloadMode() } returns true
        // the sync hasn't seen the error yet, the transfer is still downloading
        val downloading = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, updated = daysAgo(0))
        val torrentInError = hosterTorrent("r1", TransferStatus.ERROR)
        // an error nothing waits for goes right away
        val orphanInError = hosterTorrent("r2", TransferStatus.ERROR)
        every { transferService.getAll() } returns listOf(downloading)
        every { hosters.hosterTransfers } returns listOf(torrentInError, orphanInError)

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 0) { hosters.delete(torrentInError) }
        verify(exactly = 0) { transferService.delete(downloading) }
        verify(exactly = 1) { hosters.delete(orphanInError) }
    }

    @Test
    fun shouldDeleteAStalledDownloadAtTheHosterButKeepAFinishedOneWaitingForTraffic() {
        every { configurationService.isDownloadMode() } returns true
        val stalled = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, updated = daysAgo(3))
        val waiting = Transfer(source = "Premiumize", remoteId = "r2", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = daysAgo(30))
        val stalledTorrent = hosterTorrent("r1", TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        val finishedTorrent = hosterTorrent("r2", TransferStatus.READY_TO_BE_DOWNLOADED)
        every { transferService.getAll() } returns listOf(stalled, waiting)
        every { hosters.hosterTransfers } returns listOf(stalledTorrent, finishedTorrent)

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 1) { hosters.delete(stalledTorrent) }
        verify(exactly = 1) { transferService.delete(stalled) }
        verify(exactly = 0) { hosters.delete(finishedTorrent) }
        verify(exactly = 0) { transferService.delete(waiting) }
    }

    @Test
    fun shouldNotDeleteTransfersIfTheHosterListsNoTorrents() {
        every { configurationService.isDownloadMode() } returns true
        val waiting = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = daysAgo(30))
        every { transferService.getAll() } returns listOf(waiting)
        every { hosters.hosterTransfers } returns emptyList()

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 0) { transferService.delete(any()) }
    }
}

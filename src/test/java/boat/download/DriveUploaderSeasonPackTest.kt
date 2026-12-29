package boat.download

import boat.core.BoatSettings
import boat.core.TorrentFile
import boat.hoster.HosterGateway
import boat.hoster.HosterTransfer
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.library.RcloneUploader
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.transfer.QualityUpgrade
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** A season pack the queue added for missing episodes: the episodes the library has are not downloaded. */
internal class DriveUploaderSeasonPackTest {

    private val hosters: HosterGateway = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val rcloneUploader: RcloneUploader = mockk(relaxed = true)
    private val uploader = DriveUploader(
        hosters, transferService, cloudService, libraryIndex, mediaProxyService, rcloneUploader, BoatSettings.of(BoatSettings.RCLONE_DIR to "remote:")
    )

    private val series = MediaItem(title = "Kolu Pabi", type = MediaType.Series, id = "{tvdb-7}")

    /** As the queue adds it, with the queued season. */
    private fun queuedPack(season: Int? = 1) = Transfer(
        hosterName = "Kolu.Pabi.S01.1080p", source = "Premiumize", remoteId = "r1", remoteMediaId = "{tvdb-7}", mediaType = MediaType.Series,
        transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, season = season,
    )

    private fun file(name: String) = TorrentFile(id = name, name = name, filesize = 1_000, url = "https://dl.example/$name")

    private fun libraryHas(vararg episodes: Pair<Int, Int>) {
        every { libraryIndex.findExistingFilesOf(any(), any(), any(), any()) } returns emptyList()
        episodes.forEach { (season, episode) ->
            every { libraryIndex.findExistingFilesOf("Kolu Pabi", "{tvdb-7}", season, episode) } returns
                    listOf("remote:/Series-Shows/K/Kolu Pabi {tvdb-7}/Season $season/Kolu Pabi - s%02de%02d.mkv".format(season, episode))
        }
    }

    @Test
    fun shouldLeaveOutTheEpisodesTheLibraryHas() {
        libraryHas(1 to 1, 1 to 3)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E03.mkv", "Kolu.Pabi.S01E04.mkv").map { file(it) }

        val left = uploader.withoutEpisodesInTheLibrary(files, queuedPack(), series)

        assertThat(left.map { it.name }).containsExactly("Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E04.mkv")
    }

    @Test
    fun shouldLeaveOutTheSubtitlesOfAnEpisodeTheLibraryHasButKeepFilesWithoutAnEpisode() {
        libraryHas(1 to 1)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Subs/Kolu.Pabi.S01E01.en.srt", "Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.Specials.Behind.The.Scenes.mkv").map { file(it) }

        val left = uploader.withoutEpisodesInTheLibrary(files, queuedPack(), series)

        assertThat(left.map { it.name }).containsExactly("Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.Specials.Behind.The.Scenes.mkv")
    }

    @Test
    fun shouldKeepADoubleEpisodeIfOneOfItsEpisodesIsMissing() {
        libraryHas(1 to 1, 1 to 3, 1 to 4)
        val files = listOf("Kolu.Pabi.S01E01-E02.mkv", "Kolu.Pabi.S01E03E04.mkv").map { file(it) }

        val left = uploader.withoutEpisodesInTheLibrary(files, queuedPack(), series)

        assertThat(left.map { it.name }).containsExactly("Kolu.Pabi.S01E01-E02.mkv")
    }

    @Test
    fun shouldLookTheEpisodesUpByTheIdOfTheTransfer() {
        libraryHas()
        every { libraryIndex.findExistingFilesOf("Kolu Pabi", "{tvdb-other}", 1, 1) } returns listOf("x")

        // the transfer's id wins over the one of the looked up item
        assertThat(uploader.withoutEpisodesInTheLibrary(listOf(file("Kolu.Pabi.S01E01.mkv")), queuedPack(), series.copy(id = "{tvdb-other}")))
            .hasSize(1)
        assertThat(uploader.withoutEpisodesInTheLibrary(listOf(file("Kolu.Pabi.S01E01.mkv")), queuedPack().apply { remoteMediaId = null }, series.copy(id = "{tvdb-other}")))
            .isEmpty()
    }

    @Test
    fun shouldDownloadEveryEpisodeOfASeasonPickedByHand() {
        libraryHas(1 to 1, 1 to 2)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv").map { file(it) }

        // not added by the queue: a better release replaces the episodes
        assertThat(uploader.withoutEpisodesInTheLibrary(files, queuedPack(season = null), series)).isEqualTo(files)
        verify(exactly = 0) { libraryIndex.findExistingFilesOf(any(), any(), any(), any()) }
    }

    @Test
    fun shouldDownloadOnlyTheMissingEpisodesOfAQueuedPack() {
        val transfer = queuedPack()
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(HosterTransfer("Premiumize", name = "Kolu.Pabi.S01.1080p", remoteId = "r1", remoteStatusText = "finished"))
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns true
        every { mediaProxyService.findByRemoteMediaId("{tvdb-7}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E03.mkv").map { file(it) }
        libraryHas(1 to 1, 1 to 2)

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)

        verify(exactly = 1) { rcloneUploader.copyUrl("https://dl.example/Kolu.Pabi.S01E03.mkv", any(), any(), any()) }
        verify(exactly = 1) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
    }

    @Test
    fun shouldTellTheAiredEpisodesTheUploadedPackDidntHave() {
        libraryHas(1 to 4)
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..6).map { 1 to it }.toSet() + (2 to 1)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E03.mkv", "Kolu.Pabi.S01.nfo").map { file(it) }

        val missing = uploader.missingEpisodesOfThePack(queuedPack(), series, files)

        // E04 is in the library, season 2 is another season
        assertThat(missing).containsExactly(series.copy(season = 1, episode = 5), series.copy(season = 1, episode = 6))
        // picked by hand, the season is the one its name tells
        assertThat(uploader.missingEpisodesOfThePack(queuedPack(season = null), series, files)).isEqualTo(missing)
    }

    @Test
    fun shouldNotTellMissingEpisodesIfThePackCantTell() {
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..6).map { 1 to it }.toSet()
        val notNamed = listOf("Kolu Pabi S01/01.mkv", "Kolu Pabi S01/02.mkv").map { file(it) }
        val episode = queuedPack(season = null).apply { hosterName = "Kolu.Pabi.S01E02.1080p" }

        assertThat(uploader.missingEpisodesOfThePack(queuedPack(), series, notNamed)).isEmpty()
        assertThat(uploader.missingEpisodesOfThePack(episode, series, listOf(file("Kolu.Pabi.S01E02.mkv")))).isEmpty()
        assertThat(uploader.missingEpisodesOfThePack(queuedPack(), series.copy(type = MediaType.Movie), listOf(file("Kolu.Pabi.S01E02.mkv")))).isEmpty()
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns null
        assertThat(uploader.missingEpisodesOfThePack(queuedPack(), series, listOf(file("Kolu.Pabi.S01E02.mkv")))).isEmpty()
    }

    @Test
    fun shouldReplaceTheEpisodesOfASeasonQueuedForABetterQuality() {
        libraryHas(1 to 1, 1 to 2)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv").map { file(it) }

        val left = uploader.withoutEpisodesInTheLibrary(files, queuedPack().apply { upgrade = QualityUpgrade(1080) }, series)

        assertThat(left).isEqualTo(files)
    }

    @Test
    fun shouldReplaceOnlyTheEpisodesAPackWasTakenFor() {
        libraryHas(1 to 1, 1 to 2, 1 to 3)
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E03.mkv", "Kolu.Pabi.S01E04.mkv").map { file(it) }

        val left = uploader.withoutEpisodesInTheLibrary(files, queuedPack().apply { upgrade = QualityUpgrade(1080, listOf(2)) }, series)

        assertThat(left.map { it.name }).containsExactly("Kolu.Pabi.S01E02.mkv", "Kolu.Pabi.S01E04.mkv")
    }

    @Test
    fun shouldWantTheEpisodesABetterPackDidntHaveInTheBetterQuality() {
        libraryHas(1 to 1, 1 to 2, 1 to 3)
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..4).map { 1 to it }.toSet()
        val files = listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv").map { file(it) }

        // E03 is only there in the old quality, E04 not at all
        assertThat(uploader.missingEpisodesOfThePack(queuedPack().apply { upgrade = QualityUpgrade(1080) }, series, files))
            .containsExactly(series.copy(season = 1, episode = 3, minimumHeight = 1080), series.copy(season = 1, episode = 4))
        // a pack taken for single episodes isn't searched again for them
        assertThat(uploader.missingEpisodesOfThePack(queuedPack().apply { upgrade = QualityUpgrade(1080, listOf(3)) }, series, files))
            .containsExactly(series.copy(season = 1, episode = 4))
    }

    @Test
    fun shouldWantTheBetterQualityAgainAfterAFake() {
        val movie = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-1}")

        assertThat(uploader.wantedAgain(queuedPack(season = null).apply { upgrade = QualityUpgrade(1080) }, movie))
            .containsExactly(movie.copy(minimumHeight = 1080))
        assertThat(uploader.wantedAgain(queuedPack().apply { upgrade = QualityUpgrade(1080) }, series))
            .containsExactly(series.copy(season = 1, minimumHeight = 1080))
        assertThat(uploader.wantedAgain(queuedPack().apply { upgrade = QualityUpgrade(1080, listOf(2, 5)) }, series))
            .containsExactly(series.copy(season = 1, episode = 2, minimumHeight = 1080), series.copy(season = 1, episode = 5, minimumHeight = 1080))
    }

    @Test
    fun shouldOnlyTakeThePickedEpisodesOfASmallerVersionAndSearchNothingAgain() {
        libraryHas(1 to 1, 1 to 2)
        val files = (1..4).map { file("Kolu.Pabi.S01E0$it.mkv") }
        val smaller = queuedPack().apply { upgrade = QualityUpgrade(1080, listOf(1, 2), isSmaller = true) }
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..6).map { 1 to it }.toSet()

        assertThat(uploader.withoutEpisodesInTheLibrary(files, smaller, series).map { it.name }).containsExactly("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv")
        assertThat(uploader.missingEpisodesOfThePack(smaller, series, files)).isEmpty()
        assertThat(uploader.wantedAgain(smaller, series)).isEmpty()
    }

    private fun uploadOf(transfer: Transfer, files: List<TorrentFile>): List<String> {
        val uploaded = mutableListOf<String>()
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(HosterTransfer("Premiumize", name = "Kolu.Pabi.S01.1080p", remoteId = "r1", remoteStatusText = "finished"))
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), capture(uploaded), any(), any()) } returns true
        every { mediaProxyService.findByRemoteMediaId("{tvdb-7}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns files
        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()
        return uploaded
    }

    @Test
    fun shouldNotOverwriteAFileWithASmallerVersion() {
        val files = listOf("Kolu.Pabi.S01E01.1080p.mkv", "Kolu.Pabi.S01E01.1080p.en.srt", "Kolu.Pabi.S01E02.1080p.mkv").map { file(it) }
        every { rcloneUploader.freePathFor(any(), any()) } answers { firstArg() }
        every { rcloneUploader.freePathFor(match { "e01" in it.lowercase() }, 1_000) } answers {
            firstArg<String>().let { it.substringBeforeLast('.') + ".dup1." + it.substringAfterLast('.') }
        }

        val uploaded = uploadOf(queuedPack().apply { upgrade = QualityUpgrade(1080, listOf(1, 2), isSmaller = true) }, files)

        // the subtitle is there already
        assertThat(uploaded).hasSize(2)
        assertThat(uploaded[0]).endsWith(".dup1.mkv")
        assertThat(uploaded[1]).endsWith(".mkv").doesNotContain("dup")
    }

    @Test
    fun shouldStillReplaceAFileWithABetterVersion() {
        val files = listOf("Kolu.Pabi.S01E01.1080p.mkv", "Kolu.Pabi.S01E02.1080p.mkv").map { file(it) }

        uploadOf(queuedPack().apply { upgrade = QualityUpgrade(1080) }, files)

        verify(exactly = 0) { rcloneUploader.freePathFor(any(), any()) }
    }

    @Test
    fun shouldQueueTheMissingEpisodesAfterTheUploadOfAPack() {
        val transfer = queuedPack()
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(HosterTransfer("Premiumize", name = "Kolu.Pabi.S01.1080p", remoteId = "r1", remoteStatusText = "finished"))
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns true
        every { mediaProxyService.findByRemoteMediaId("{tvdb-7}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv").map { file(it) }
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..3).map { 1 to it }.toSet()
        libraryHas()
        val queued = mutableListOf<MediaItem>()
        uploader.onWantedAgain = { queued.addAll(it) }

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)

        assertThat(queued).containsExactly(series.copy(season = 1, episode = 3))
    }

    @Test
    fun shouldNotQueueTheMissingEpisodesIfTheUploadFailed() {
        val transfer = queuedPack()
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(HosterTransfer("Premiumize", name = "Kolu.Pabi.S01.1080p", remoteId = "r1", remoteStatusText = "finished"))
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false
        every { mediaProxyService.findByRemoteMediaId("{tvdb-7}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns listOf("Kolu.Pabi.S01E01.mkv", "Kolu.Pabi.S01E02.mkv").map { file(it) }
        every { mediaProxyService.airedEpisodes("{tvdb-7}", any()) } returns (1..3).map { 1 to it }.toSet()
        libraryHas()
        val queued = mutableListOf<MediaItem>()
        uploader.onWantedAgain = { queued.addAll(it) }

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(queued).isEmpty()
    }
}

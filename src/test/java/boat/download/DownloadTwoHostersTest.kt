package boat.download

import boat.hoster.TestHosters
import boat.library.CloudFileService
import boat.library.CloudService
import boat.media.MediaProxyService
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.transfer.TransferService
import boat.search.SearchHit
import boat.core.HttpHelper
import boat.library.RcloneUploader
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.dao.OptimisticLockingFailureException
import boat.library.LibraryIndex
import boat.hoster.Alldebrid

/** Premiumize and AllDebrid together: each transfer stays with its own hoster and its traffic. */
internal class DownloadTwoHostersTest {

    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private lateinit var download: DownloadParts

    private val hash = "10e93389d579ba4538c68b8d297268a81620fae2"
    private val magnet = "magnet:?xt=urn:btih:$hash&dn=Ivakisaka.2010.1080p"

    @BeforeEach
    fun setUp() {
        every { cloudService.freeSpaceInBytes } returns null
        premiumizeTrafficLeftInGB(500.0)
        every { httpHelper.getPage(match { it.contains("premiumize.me/account?") }) } returns "<html><body></body></html>"
        alldebrid("v4/user", """{"status":"success","data":{"user":{"isPremium":true,"isTrial":false}}}""")
        download = DownloadParts(
            listOf(TestHosters.premiumize(httpHelper), TestHosters.alldebrid(httpHelper)), transferService, cloudService, mockk<LibraryIndex>(relaxed = true),
            mockk<MediaProxyService>(relaxed = true), mockk<RcloneUploader>(relaxed = true)
        )
    }

    private fun premiumizeTrafficLeftInGB(gb: Double) {
        every { httpHelper.getPage(match { it.contains("account/info") }, anyNullable(), any(), any()) } returns "{\"limit_used\": ${1.0 - gb / 1024.0}}"
    }

    private fun alldebrid(endpoint: String, json: String) {
        every { httpHelper.postPageResponse("https://api.alldebrid.com/$endpoint", any(), any()) } returns HttpHelper.PageResponse(200, json)
    }

    private fun stubTransfers(vararg transfers: Transfer) {
        every { transferService.getAll() } returns transfers.toList()
        every { transferService.getById(any()) } answers { transfers.firstOrNull { it.id == firstArg<String>() } }
    }

    /** Premiumize still has the same torrent, finished, e.g. from an older transfer. */
    private fun premiumizeHasTheTorrentToo() {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns
                "{\"status\":\"success\",\"transfers\":[{\"id\":\"premiumize-1\",\"name\":\"Ivakisaka.2010.1080p\",\"status\":\"finished\"," +
                "\"folder_id\":\"folder-1\",\"file_id\":null,\"src\":\"$magnet\",\"message\":\"\",\"progress\":1}]}"
    }

    private fun alldebridHasTheTorrent(statusCode: Int) {
        alldebrid(
            "v4.1/magnet/status",
            """{"status":"success","data":{"magnets":[{"id":777,"filename":"Ivakisaka.2010.1080p","hash":"$hash","size":1000,
               "status":"x","statusCode":$statusCode,"downloaded":500,"downloadSpeed":10}]}}"""
        )
    }

    private fun gb(gb: Long) = gb * 1024 * 1024 * 1024

    @Test
    fun shouldMatchATransferOnlyWithATorrentAtItsOwnHoster() {
        premiumizeHasTheTorrentToo()
        // just added, AllDebrid doesn't list it yet
        alldebrid("v4.1/magnet/status", """{"status":"success","data":{"magnets":[]}}""")
        val transfer = Transfer(hosterName = "Ivakisaka.2010.1080p", source = "Alldebrid", uri = magnet, remoteId = "777", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER)
        stubTransfers(transfer)

        download.sync.updateTransferStatus()

        assertThat(transfer.remoteId).isEqualTo("777")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)

        alldebridHasTheTorrent(statusCode = 1)
        download.sync.updateTransferStatus()
        assertThat(transfer.remoteId).isEqualTo("777")
        assertThat(transfer.transferStatus).isNotEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    @Test
    fun shouldNotTakeAnotherReleaseTheUserAddedAtTheHosterForATransfer() {
        // boat's transfer isn't listed yet, the user's own magnet of the same title is
        alldebrid(
            "v4.1/magnet/status",
            """{"status":"success","data":{"magnets":[{"id":555,"filename":"Ivakisaka.2010.1080p","hash":"0123456789abcdef0123456789abcdef01234567","size":1000,
               "status":"Ready","statusCode":4}]}}"""
        )
        val transfer = Transfer(hosterName = "Ivakisaka.2010.1080p", source = "Alldebrid", uri = magnet, remoteId = "777", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER)
        stubTransfers(transfer)

        download.sync.updateTransferStatus()

        assertThat(transfer.remoteId).isEqualTo("777")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)
    }

    @Test
    fun shouldDownloadATransferFromItsOwnHoster() {
        premiumizeHasTheTorrentToo()
        alldebridHasTheTorrent(statusCode = 4)
        val transfer = Transfer(hosterName = "Ivakisaka.2010.1080p", source = "Alldebrid", uri = magnet, remoteId = "777", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED)
        stubTransfers(transfer)

        download.uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { httpHelper.postPageResponse("https://api.alldebrid.com/v4/magnet/files", "id%5B%5D=777", any()) }
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("folder/list") || it.contains("item/details") }, anyNullable(), any(), any()) }
    }

    @Test
    fun shouldCheckADownloadAgainstTheTrafficOfItsOwnHoster() {
        premiumizeTrafficLeftInGB(10.0)
        val atPremiumize = Transfer(hosterName = "P", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = gb(20))
        val atAlldebrid = Transfer(hosterName = "A", source = "Alldebrid", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = gb(20))

        stubTransfers(atPremiumize)
        // AllDebrid's traffic doesn't help a transfer at Premiumize
        assertThat(download.uploader.getTransferToBeDownloaded()).isNull()
        stubTransfers(atPremiumize, atAlldebrid)
        assertThat(download.uploader.getTransferToBeDownloaded()).isEqualTo(atAlldebrid)
    }

    @Test
    fun shouldTellTheTrafficOfEachHoster() {
        premiumizeTrafficLeftInGB(10.0)

        val traffic = download.hosters.getRemainingTrafficInMBByHoster()

        assertThat(traffic.keys).containsExactly("Premiumize", "Alldebrid")
        assertThat(traffic["Premiumize"]).isEqualTo(10.0 * 1024)
        assertThat(traffic["Alldebrid"]).isEqualTo(Alldebrid.UNLIMITED_TRAFFIC_MB)
        assertThat(download.hosters.getRemainingTrafficInMB()).isEqualTo(10.0 * 1024 + Alldebrid.UNLIMITED_TRAFFIC_MB)
    }

    private fun premiumizeCacheCheck(cached: Boolean) {
        every { httpHelper.getPage(match { it.contains("cache/check") }, anyNullable(), any(), any()) } returns "{\"status\":\"success\",\"response\":[$cached]}"
    }

    private fun failedAt(source: String, sizeInGB: Long = 20) = Transfer(
        hosterName = "Ivakisaka.2010.1080p", source = source, uri = magnet, remoteId = null, sizeInBytes = gb(sizeInGB),
        transferStatus = TransferStatus.ERROR,
    )

    private fun restartWithNothingAtTheHosters(transfer: Transfer): String {
        every { httpHelper.getPage(match { it.contains("transfer/list") }, anyNullable(), any(), any()) } returns "{\"status\":\"success\",\"transfers\":[]}"
        alldebrid("v4.1/magnet/status", """{"status":"success","data":{"magnets":[]}}""")
        stubTransfers(transfer)
        return download.commands.restartTransfer(transfer.id)
    }

    @Test
    fun shouldRestartAtTheHosterWhichHasTheTorrentCached() {
        premiumizeCacheCheck(true)
        val transfer = failedAt("Alldebrid")

        val message = restartWithNothingAtTheHosters(transfer)

        assertThat(transfer.source).isEqualTo("Premiumize")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(message).contains("Premiumize instead of Alldebrid")
    }

    @Test
    fun shouldRestartAtPremiumizeIfTheTorrentIsNotCached() {
        premiumizeCacheCheck(false)
        val transfer = failedAt("Alldebrid")

        restartWithNothingAtTheHosters(transfer)

        assertThat(transfer.source).isEqualTo("Premiumize")
    }

    @Test
    fun shouldRestartAtAnotherHosterIfPremiumizeHasLittleTrafficLeft() {
        premiumizeTrafficLeftInGB(50.0)
        premiumizeCacheCheck(false)
        val transfer = failedAt("Premiumize")

        restartWithNothingAtTheHosters(transfer)

        assertThat(transfer.source).isEqualTo("Alldebrid")
    }

    @Test
    fun shouldRestartAtTheCachedHosterOnlyWithEnoughTrafficLeftThere() {
        premiumizeTrafficLeftInGB(10.0)
        premiumizeCacheCheck(true)
        val transfer = failedAt("Premiumize")

        val message = restartWithNothingAtTheHosters(transfer)

        assertThat(transfer.source).isEqualTo("Alldebrid")
        assertThat(message).contains("Alldebrid instead of Premiumize")
    }

    @Test
    fun shouldRestartAtTheSameHosterIfItIsStillTheBestOne() {
        premiumizeTrafficLeftInGB(50.0)
        premiumizeCacheCheck(false)
        val transfer = failedAt("Alldebrid")

        val message = restartWithNothingAtTheHosters(transfer)

        assertThat(transfer.source).isEqualTo("Alldebrid")
        assertThat(message).endsWith("adding to Alldebrid again")
    }

    @Test
    fun shouldKeepTheHosterIfItsFilesAreReady() {
        premiumizeCacheCheck(true)
        alldebridHasTheTorrent(statusCode = 4)
        val transfer = failedAt("Alldebrid").apply { remoteId = "777" }
        stubTransfers(transfer)

        download.commands.restartTransfer(transfer.id)

        assertThat(transfer.source).isEqualTo("Alldebrid")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    /** Finished at Premiumize, which has no traffic for it. */
    private fun restartWithoutTraffic(): Pair<Transfer, String> {
        premiumizeTrafficLeftInGB(0.0)
        premiumizeCacheCheck(true)
        premiumizeHasTheTorrentToo()
        val transfer = failedAt("Premiumize").apply { remoteId = "premiumize-1"; transferStatus = TransferStatus.WAITING_FOR_TRAFFIC }
        stubTransfers(transfer)
        return transfer to download.commands.restartTransfer(transfer.id)
    }

    private fun verifyDeletedAtPremiumize(times: Int) =
        verify(exactly = times) { httpHelper.getPage(match { it.contains("transfer/delete") }, anyNullable(), any(), any()) }

    @Test
    fun shouldRestartAtAnotherHosterIfTheFilesAreReadyButTheTrafficIsUsedUp() {
        alldebrid("v4.1/magnet/status", """{"status":"success","data":{"magnets":[]}}""")

        val (transfer, message) = restartWithoutTraffic()

        assertThat(transfer.source).isEqualTo("Alldebrid")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(transfer.remoteId).isNull()
        assertThat(message).contains("not enough traffic left at Premiumize, adding to Alldebrid instead")
        verifyDeletedAtPremiumize(1)
    }

    @Test
    fun shouldKeepTheReadyFilesIfNoOtherHosterHasTrafficOrTheSaveFails() {
        alldebrid("v4.1/magnet/status", """{"status":"success","data":{"magnets":[]}}""")
        every { transferService.save(any()) } throws OptimisticLockingFailureException("changed")
        assertThat(restartWithoutTraffic().second).contains("changed meanwhile")

        every { transferService.save(any()) } returns Unit
        alldebrid("v4/user", """{"status":"success","data":{"user":{"isPremium":false,"isTrial":false}}}""")
        download.hosters.forgetRemainingTraffic()
        val (transfer, message) = restartWithoutTraffic()

        assertThat(transfer.source).isEqualTo("Premiumize")
        assertThat(transfer.remoteId).isEqualTo("premiumize-1")
        assertThat(message).contains("still waits for traffic at Premiumize")
        verifyDeletedAtPremiumize(0)
    }

    private fun addQueued(vararg torrents: SearchHit): QueuedTorrentResult {
        every { transferService.save(any()) } returns Unit
        return download.commands.addQueuedTorrentToTransfer(torrents.toList())
    }

    private fun addedTo(result: QueuedTorrentResult) =
        (result as QueuedTorrentResult.Added).hoster

    private fun alldebridTrialWithGB(gb: Double) =
        alldebrid("v4/user", """{"status":"success","data":{"user":{"isPremium":true,"isTrial":true,"remainingTrialQuota":${gb * 1024}}}}""")

    private fun cachedAtPremiumize(seeders: Int = 5) = SearchHit.of(magnet).copy(sizeInMB = 10.0 * 1024, cached = listOf("Premiumize"), seeder = seeders)

    private fun alive(name: String) = SearchHit.of("magnet:?xt=urn:btih:${"1".repeat(40)}&dn=$name").copy(sizeInMB = 10.0 * 1024, seeder = 20)

    @Test
    fun shouldAddAQueuedTorrentToTheHosterWhichHasItCached() {
        premiumizeTrafficLeftInGB(150.0)

        assertThat(addedTo(addQueued(cachedAtPremiumize()))).isEqualTo("Premiumize")
    }

    @Test
    fun shouldAddAQueuedTorrentToTheHosterWithTheMostTrafficIfTheCachedOneHasNotEnoughForIt() {
        premiumizeTrafficLeftInGB(9.0)

        assertThat(addedTo(addQueued(cachedAtPremiumize()))).isEqualTo("Alldebrid")
    }

    @Test
    fun shouldAddAQueuedTorrentWhichIsNotCachedToTheHosterWithTheMostTraffic() {
        premiumizeTrafficLeftInGB(100.0)
        alldebridTrialWithGB(20.0)

        assertThat(addedTo(addQueued(alive("Ivakisaka.2010")))).isEqualTo("Premiumize")

        alldebridTrialWithGB(120.0)
        // the traffic is reused for a short time
        download = DownloadParts(
            listOf(TestHosters.premiumize(httpHelper), TestHosters.alldebrid(httpHelper)), transferService, cloudService, mockk<LibraryIndex>(relaxed = true),
            mockk<MediaProxyService>(relaxed = true), mockk<RcloneUploader>(relaxed = true)
        )
        assertThat(addedTo(addQueued(alive("Ivakisaka.2010")))).isEqualTo("Alldebrid")
    }

    @Test
    fun shouldAddATorrentTheUserPicksLikeAQueuedOne() {
        premiumizeTrafficLeftInGB(100.0)
        alldebridTrialWithGB(20.0)
        val saved = slot<Transfer>()
        every { transferService.save(capture(saved)) } returns Unit

        // AllDebrid has less traffic left
        download.commands.addTorrentToTransfer(alive("Ivakisaka.2010"))
        assertThat(saved.captured.source).isEqualTo("Premiumize")
        // cached first, though with less traffic
        download.commands.addTorrentToTransfer(cachedAtPremiumize().copy(cached = listOf("Alldebrid")))
        assertThat(saved.captured.source).isEqualTo("Alldebrid")

        assertThat(addedTo(addQueued(alive("Ivakisaka.2010")))).isEqualTo("Premiumize")
        assertThat(addedTo(addQueued(cachedAtPremiumize().copy(cached = listOf("Alldebrid"))))).isEqualTo("Alldebrid")
    }

    @Test
    fun shouldAddATorrentTheUserPicksToTheCachingHosterWithTheMostTrafficLeft() {
        premiumizeTrafficLeftInGB(500.0)
        val saved = slot<Transfer>()
        every { transferService.save(capture(saved)) } returns Unit

        // cached at both: AllDebrid has more traffic left, Premiumize the lower prio
        for (seeders in listOf(5, 0)) {
            download.commands.addTorrentToTransfer(cachedAtPremiumize(seeders).copy(cached = listOf("Premiumize", "Alldebrid")))
            assertThat(saved.captured.source).isEqualTo("Alldebrid")
        }
    }

    @Test
    fun shouldAddACachedTorrentWithSeedersTheUserPicksToTheHosterWhichHasItCached() {
        alldebridTrialWithGB(500.0)
        val saved = slot<Transfer>()
        every { transferService.save(capture(saved)) } returns Unit

        // Premiumize has less traffic and the lower prio, but only AllDebrid has it cached
        download.commands.addTorrentToTransfer(cachedAtPremiumize().copy(cached = listOf("Alldebrid")))

        assertThat(saved.captured.source).isEqualTo("Alldebrid")
    }

    @Test
    fun shouldAddAQueuedCachedTorrentWithoutSeedersOnlyToTheHosterWhichHasItCached() {
        premiumizeTrafficLeftInGB(150.0)

        assertThat(addedTo(addQueued(cachedAtPremiumize(seeders = 0), alive("Ivakisaka.2010")))).isEqualTo("Premiumize")
    }

    @Test
    fun shouldSkipAQueuedCachedTorrentWithoutSeedersIfItsHosterHasNotEnoughTraffic() {
        premiumizeTrafficLeftInGB(5.0)
        val next = alive("Ivakisaka.2010")

        val result = addQueued(cachedAtPremiumize(seeders = 0), next)

        assertThat(result).isEqualTo(QueuedTorrentResult.Added(next, "Alldebrid"))
    }

    @Test
    fun shouldTellAQueuedEntryToWaitIfThereAreOnlyCachedTorrentsWithoutSeeders() {
        premiumizeTrafficLeftInGB(5.0)

        assertThat(addQueued(cachedAtPremiumize(seeders = 0), cachedAtPremiumize(seeders = -1)))
            .isEqualTo(QueuedTorrentResult.WaitsForTrafficOfCachedHoster)
        assertThat(addQueued()).isEqualTo(QueuedTorrentResult.NothingDownloadable)
        verify(exactly = 0) { transferService.save(any()) }
    }

    @Test
    fun shouldAddACachedTorrentWithoutSeedersTheUserPicksToItsHosterOrNotAtAll() {
        premiumizeTrafficLeftInGB(20.0)
        val saved = slot<Transfer>()
        every { transferService.save(capture(saved)) } returns Unit

        // less than the 30 GB margin, but enough for it: AllDebrid can't download it without seeders
        assertThat(download.commands.addTorrentToTransfer(cachedAtPremiumize(seeders = 0))).isTrue
        assertThat(saved.captured.source).isEqualTo("Premiumize")

        premiumizeTrafficLeftInGB(5.0)
        download = DownloadParts(
            listOf(TestHosters.premiumize(httpHelper), TestHosters.alldebrid(httpHelper)), transferService, cloudService, mockk<LibraryIndex>(relaxed = true),
            mockk<MediaProxyService>(relaxed = true), mockk<RcloneUploader>(relaxed = true)
        )
        assertThat(download.commands.addTorrentToTransfer(cachedAtPremiumize(seeders = 0))).isFalse
        verify(exactly = 1) { transferService.save(any()) }
        assertThat(download.hosters.canTakeCached(cachedAtPremiumize(seeders = 0))).isFalse
    }
}

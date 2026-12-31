package boat.download

import boat.hoster.AddTransferResult
import boat.hoster.HosterCounts
import boat.hoster.HosterEvent
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.hoster.MultifileHoster
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/** The queue sends a hoster only as many transfers as it has active slots free. */
internal class TransferSyncActiveLimitTest {

    private val transferService: TransferService = mockk(relaxed = true)
    private val listed = mutableListOf<HosterTransfer>()
    private var added = 0
    private val hoster: MultifileHoster = mockk(relaxed = true) {
        every { getName() } returns "Hoster"
        every { getMaximumActiveTransfers() } returns 3
        every { getTransfers() } answers { listed.toList() }
        every { addToDownloadQueue(any()) } answers { added++; AddTransferResult("added", "r$added") }
    }
    private val sync = TransferSync(HosterGateway(listOf(hoster)), transferService)

    private fun waiting(n: Int) = (1..n).map { Transfer(id = "w$it", source = "Hoster", uri = "magnet:?xt=urn:btih:%040x".format(it), transferStatus = TransferStatus.ADDED) }

    private fun atHoster(status: TransferStatus, n: Int = 1) = List(n) { HosterTransfer("Hoster", remoteId = "x$it", remoteTransferStatus = status) }

    @Test
    fun shouldSendOnlyAsManyAsTheHosterHasSlotsFree() {
        val transfers = waiting(5)
        every { transferService.getAll() } returns transfers
        // one active and one ready torrent, only the active one takes a slot
        listed += atHoster(TransferStatus.DOWNLOADING_TO_MULTIHOSTER) + atHoster(TransferStatus.READY_TO_BE_DOWNLOADED)

        sync.addTransfersToDownloadQueue()

        verify(exactly = 2) { hoster.addToDownloadQueue(any()) }
        assertThat(transfers.map { it.transferStatus }).containsExactly(
            TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.ADDED, TransferStatus.ADDED, TransferStatus.ADDED,
        )
        // the waiting ones are not counted as rejected
        assertThat(transfers.drop(2).map { it.failedAddsToHoster }).containsOnly(0)
    }

    @Test
    fun shouldGiveTheFreeSlotToThePrioritizedTransfer() {
        val transfers = waiting(3).onEach { it.prioritized = it.id == "w3" }
        every { transferService.getAll() } returns transfers
        listed += atHoster(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 2)

        sync.addTransfersToDownloadQueue()

        assertThat(transfers.map { it.transferStatus }).containsExactly(TransferStatus.ADDED, TransferStatus.ADDED, TransferStatus.ADDED_TO_MULTIHOSTER)
    }

    @Test
    fun shouldSendCachedTransfersToAFullHosterWhichNeedsNoSlotForThem() {
        val transfers = waiting(3).onEach { it.cachedAtHoster = it.id != "w1" }
        every { transferService.getAll() } returns transfers
        listed += atHoster(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 3)

        sync.addTransfersToDownloadQueue()
        verify(exactly = 0) { hoster.addToDownloadQueue(any()) }

        every { hoster.startsCachedWithoutSlot() } returns true
        sync.addTransfersToDownloadQueue()
        assertThat(transfers.map { it.transferStatus }).containsExactly(
            TransferStatus.ADDED, TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.ADDED_TO_MULTIHOSTER,
        )
    }

    @Test
    fun shouldLeaveTheSlotsFreeWhichAreKeptForCachedTorrents() {
        every { transferService.getAll() } returns waiting(3)
        every { hoster.getSlotsKeptForCached() } returns 1

        sync.addTransfersToDownloadQueue()

        verify(exactly = 2) { hoster.addToDownloadQueue(any()) }
    }

    @Test
    fun shouldCountWhatBecomesOfTheTorrentsWhichWereNotCached() {
        val counted = mutableListOf<Triple<String, HosterEvent, Boolean>>()
        val statistics = object : HosterStatistics {
            override fun count(hoster: String, event: HosterEvent, takenOver: Boolean) { counted += Triple(hoster, event, takenOver) }
            override fun all() = emptyList<HosterCounts>()
        }
        val gateway = HosterGateway(listOf(hoster)).apply { transfersTtl = Duration.ZERO }
        val counting = TransferSync(gateway, transferService, statistics)
        val transfers = waiting(3)
        transfers[1].triedHosters = listOf("Other")
        transfers[2].cachedAtHoster = true
        every { transferService.getAll() } returns transfers

        counting.addTransfersToDownloadQueue()
        assertThat(counted).containsExactly(Triple("Hoster", HosterEvent.ADDED, false), Triple("Hoster", HosterEvent.ADDED, true))

        counted.clear()
        listed += listOf("r1" to TransferStatus.ERROR, "r2" to TransferStatus.READY_TO_BE_DOWNLOADED, "r3" to TransferStatus.READY_TO_BE_DOWNLOADED)
            .map { (id, status) -> HosterTransfer("Hoster", remoteId = id, remoteTransferStatus = status) }
        // only once, however often the hoster tells it
        repeat(2) { counting.updateTransferStatus() }
        assertThat(counted).containsExactly(Triple("Hoster", HosterEvent.FAILED, false), Triple("Hoster", HosterEvent.FINISHED, true))
    }

    @Test
    fun shouldSendNothingToAFullHoster() {
        every { transferService.getAll() } returns waiting(2)
        listed += atHoster(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 3)

        sync.addTransfersToDownloadQueue()

        verify(exactly = 0) { hoster.addToDownloadQueue(any()) }
    }

    @Test
    fun shouldCountTransfersSentToTheHosterWhichItDoesNotListYet() {
        // e.g. queued by the hoster, not in its list
        val sent = (1..3).map { Transfer(id = "s$it", source = "Hoster", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER) }
        every { transferService.getAll() } returns sent + waiting(1)

        sync.addTransfersToDownloadQueue()

        verify(exactly = 0) { hoster.addToDownloadQueue(any()) }
    }
}

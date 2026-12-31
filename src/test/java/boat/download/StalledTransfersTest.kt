package boat.download

import boat.hoster.HosterEvent
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.hoster.MultifileHoster
import boat.search.SearchHit
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle.syncedWithHoster
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.dao.OptimisticLockingFailureException
import java.time.Duration
import java.time.Instant

/** A torrent without progress goes from hoster to hoster, each tries it once. */
internal class StalledTransfersTest {

    private val now = Instant.now()
    private val hash = "a".repeat(40)
    private val transferService: TransferService = mockk(relaxed = true)
    private val statistics: HosterStatistics = mockk(relaxed = true)
    private val first = hoster("First", 1)
    private val second = hoster("Second", 2)
    private val stalled = StalledTransfers(transferService, HosterGateway(listOf(first, second)).apply { transfersTtl = Duration.ZERO }, statistics)

    private fun hoster(name: String, prio: Int): MultifileHoster = mockk(relaxed = true) {
        every { getName() } returns name
        every { getPrio() } returns prio
        every { getRemainingTrafficInMB() } returns 1_000_000.0
        every { getMaximumActiveTransfers() } returns 2
        every { cachedTorrentFiles(any()) } returns emptyMap()
        every { getTransfers() } returns emptyList()
    }

    /** At its hoster without progress for [hours]; the speed changed just now. */
    private fun transfer(hours: Long, status: TransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, atHoster: TransferStatus = status): Transfer {
        val transfer = Transfer(
            source = "First", remoteId = "r-1", uri = "magnet:?xt=urn:btih:$hash", sizeInBytes = 1024, transferStatus = status,
            progressInPercentage = 0.4, updated = now, progressedAt = now.minus(Duration.ofHours(hours)),
        )
        every { transferService.getAll() } returns listOf(transfer)
        every { first.getTransfers() } returns listOf(HosterTransfer("First", remoteId = "r-1", remoteTransferStatus = atHoster))
        return transfer
    }

    @Test
    fun shouldMoveATorrentWithoutProgressForADayToTheNextHoster() {
        val transfer = transfer(hours = 24)

        stalled.moveToNextHoster(now)

        assertThat(transfer.source).isEqualTo("Second")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(transfer.triedHosters).containsExactly("First")
        assertThat(transfer.remoteId).isNull()
        assertThat(transfer.progressInPercentage).isZero()
        assertThat(transfer.feedbackMessage).isEqualTo("no progress at First for 24 h, goes to Second")
        verifyOrder { transferService.save(transfer); first.delete(any()) }
        verify(exactly = 1) { statistics.count("First", HosterEvent.STALLED, false) }
    }

    @Test
    fun shouldLeaveOneWhichMadeProgressOrIsFinishedOrAFake() {
        for (transfer in listOf(
            { transfer(hours = 23) },
            { transfer(hours = 90, status = TransferStatus.READY_TO_BE_DOWNLOADED) },
            { transfer(hours = 90, status = TransferStatus.ERROR, atHoster = TransferStatus.READY_TO_BE_DOWNLOADED) },
            { transfer(hours = 90).also { it.uri = "https://example.org/file.mkv" } },
        )) {
            assertThat(transfer().also { stalled.moveToNextHoster(now) }.source).isEqualTo("First")
        }
        verify(exactly = 0) { transferService.save(any()); first.delete(any()) }
    }

    @Test
    fun shouldMoveOneItsHosterGaveUpOnWithoutCountingItAgain() {
        val transfer = transfer(hours = 24, status = TransferStatus.ERROR).apply { errorSince = now }

        stalled.moveToNextHoster(now)

        assertThat(transfer.source).isEqualTo("Second")
        assertThat(transfer.errorSince).isNull()
        assertThat(transfer.feedbackMessage).startsWith("First gave up on it")
        verify(exactly = 0) { statistics.count(any(), any(), any()) }
    }

    @Test
    fun shouldStayIfNoOtherHosterCanTakeItNow() {
        val tried = transfer(hours = 50).apply { triedHosters = listOf("Second") }
        stalled.moveToNextHoster(now)
        assertThat(tried.source).isEqualTo("First")

        val full = transfer(hours = 50)
        every { second.getMaximumActiveTransfers() } returns 0
        stalled.moveToNextHoster(now)
        assertThat(full.source).isEqualTo("First")
        verify(exactly = 0) { transferService.save(any()); first.delete(any()) }
    }

    @Test
    fun shouldKeepTheTorrentIfTheTransferChangedMeanwhile() {
        transfer(hours = 24)
        every { transferService.save(any()) } throws OptimisticLockingFailureException("changed")

        stalled.moveToNextHoster(now)

        verify(exactly = 0) { first.delete(any()); statistics.count(any(), any(), any()) }
    }

    private fun waitingForTraffic(vararg ids: String): List<Transfer> {
        every { first.getRemainingTrafficInMB() } returns 0.0
        every { second.startsCachedWithoutSlot() } returns true
        val transfers = ids.map {
            Transfer(source = "First", remoteId = it, uri = "magnet:?xt=urn:btih:$hash", sizeInBytes = 100L * 1024 * 1024, transferStatus = TransferStatus.WAITING_FOR_TRAFFIC)
        }
        every { transferService.getAll() } returns transfers
        every { first.getTransfers() } returns ids.map { HosterTransfer("First", remoteId = it, remoteTransferStatus = TransferStatus.READY_TO_BE_DOWNLOADED) }
        return transfers
    }

    private fun cachedAtSecond() {
        every { second.cachedTorrentFiles(any()) } answers { firstArg<List<SearchHit>>().associate { it.torrentId to null } }
    }

    @Test
    fun shouldMoveOneWaitingForTrafficToTheHosterWhichHasItCached() {
        val transfer = waitingForTraffic("r-1").single()
        cachedAtSecond()

        stalled.moveWaitingForTraffic()

        assertThat(transfer.source).isEqualTo("Second")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(transfer.cachedAtHoster).isTrue()
        assertThat(transfer.remoteId).isNull()
        // the first one did its part, it may get the torrent again
        assertThat(transfer.triedHosters).isEmpty()
        verifyOrder { transferService.save(transfer); first.delete(any()) }
        verify(exactly = 0) { statistics.count(any(), any(), any()) }
    }

    @Test
    fun shouldKeepOneWaitingForTrafficWhichIsNotCachedElsewhereOrHasTrafficAgain() {
        val uncached = waitingForTraffic("r-1").single()
        stalled.moveWaitingForTraffic()
        assertThat(uncached.source).isEqualTo("First")

        val trafficIsBack = waitingForTraffic("r-1").single()
        cachedAtSecond()
        every { first.getRemainingTrafficInMB() } returns 200.0
        StalledTransfers(transferService, HosterGateway(listOf(first, second)), statistics).moveWaitingForTraffic()
        assertThat(trafficIsBack.source).isEqualTo("First")
        verify(exactly = 0) { transferService.save(any()); first.delete(any()) }
    }

    @Test
    fun shouldGiveTheTrafficOfTheOtherHosterToThePrioritizedTransferFirst() {
        val transfers = waitingForTraffic("r-1", "r-2").onEach { it.prioritized = it.remoteId == "r-2" }
        cachedAtSecond()
        every { second.getRemainingTrafficInMB() } returns 150.0

        stalled.moveWaitingForTraffic()

        assertThat(transfers.map { it.source }).containsExactly("First", "Second")
    }

    @Test
    fun shouldOnlyMoveAsManyAsTheOtherHosterHasTrafficFor() {
        val transfers = waitingForTraffic("r-1", "r-2", "r-3")
        cachedAtSecond()
        every { second.getRemainingTrafficInMB() } returns 250.0

        stalled.moveWaitingForTraffic()

        assertThat(transfers.map { it.source }).containsExactly("Second", "Second", "First")
        verify(exactly = 2) { first.delete(any()) }
    }

    @Test
    fun shouldKeepTheFilesIfTheWaitingTransferChangedMeanwhile() {
        waitingForTraffic("r-1")
        cachedAtSecond()
        every { transferService.save(any()) } throws OptimisticLockingFailureException("changed")

        stalled.moveWaitingForTraffic()

        verify(exactly = 0) { first.delete(any()) }
    }

    @Test
    fun shouldOnlyTakeWhatTheHosterDownloadedAsProgress() {
        val long = now.minus(Duration.ofHours(20))
        fun synced(status: TransferStatus, progress: Double) = transfer(hours = 20).apply { progressedAt = long }
            .also { it.syncedWithHoster(status, progress, Duration.ofHours(3), 77, "r-1") }.progressedAt!!

        assertThat(synced(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 0.4)).isEqualTo(long)
        assertThat(synced(TransferStatus.ADDED_TO_MULTIHOSTER, 0.4)).isEqualTo(long)
        assertThat(synced(TransferStatus.ERROR, 0.0)).isEqualTo(long)
        assertThat(synced(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 0.41)).isAfter(long)
        assertThat(synced(TransferStatus.UPLOADING_TO_MULTIHOSTER, 0.4)).isAfter(long)
    }
}

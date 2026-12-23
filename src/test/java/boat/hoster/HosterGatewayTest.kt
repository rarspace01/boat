package boat.hoster

import boat.search.SearchHit
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Which hoster a torrent goes to, and what the gateway does for a transfer of a hoster it doesn't know. */
internal class HosterGatewayTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    private fun hoster(
        name: String, prio: Int, trafficInMB: Double, transfers: List<HosterTransfer> = emptyList(), maxSizeInMB: Long = 0,
    ): MultifileHoster = mockk(relaxed = true) {
        every { getName() } returns name
        every { getMaximumTorrentSizeInBytes() } returns maxSizeInMB * 1024 * 1024
        every { getPrio() } returns prio
        every { getRemainingTrafficInMB() } returns trafficInMB
        every { getTransfers() } returns transfers
    }

    private val small = SearchHit("E", name = "Small", magnetUri = "magnet:?xt=urn:btih:$hash", sizeInMB = 100.0)

    private fun active(source: String, count: Int) = List(count) { i ->
        HosterTransfer(source = source, remoteId = "$source-$i", remoteTransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
    }

    @Test
    fun shouldTakeACachedTorrentOnlyAtACachingHosterWithTrafficForIt() {
        val gateway = HosterGateway(listOf(hoster("First", 1, 50.0), hoster("Second", 2, 500.0)))

        assertThat(gateway.canTakeCached(small)).isFalse()
        assertThat(gateway.canTakeCached(small.copy(cached = listOf("First")))).isFalse()
        assertThat(gateway.canTakeCached(small.copy(cached = listOf("First", "Second")))).isTrue()
        assertThat(gateway.selectHoster(small.copy(cached = listOf("First"), seeder = 0), emptyList())).isNull()
        assertThat(gateway.selectHoster(small.copy(cached = listOf("First"), seeder = 5), emptyList())!!.getName()).isEqualTo("Second")
    }

    @Test
    fun shouldPreferTheCachingHosterThenTheOneWithTheLowestPrio() {
        val first = hoster("First", 1, 200_000.0)
        val second = hoster("Second", 2, 500_000.0)
        val third = hoster("Third", 3, 300_000.0)
        val gateway = HosterGateway(listOf(first, second, third))

        assertThat(gateway.selectHoster(small.copy(seeder = 5), emptyList())).isSameAs(first)
        assertThat(gateway.selectHoster(small.copy(seeder = 5, cached = listOf("First")), emptyList())).isSameAs(first)
        assertThat(gateway.selectHoster(small.copy(seeder = 0, cached = listOf("First", "Third")), emptyList())).isSameAs(third)
        // equal traffic: the lowest prio
        assertThat(HosterGateway(listOf(hoster("B", 2, 1000.0), hoster("A", 1, 1000.0))).selectHoster(small, emptyList())!!.getName()).isEqualTo("A")
    }

    @Test
    fun shouldSendUncachedTorrentsToPremiumizeThenTorboxThenAlldebrid() {
        val uncached = small.copy(seeder = 5)
        fun select(premiumizeGB: Int, premiumizeActive: Int = 0, torboxActive: Int = 0, torrent: SearchHit = uncached): String {
            val premiumize = hoster("Premiumize", TestHosters.premiumize(mockk()).getPrio(), premiumizeGB * 1024.0, active("Premiumize", premiumizeActive))
            val torbox = hoster("Torbox", Torbox(mockk(), { "key" }).getPrio(), Torbox.UNLIMITED_TRAFFIC_MB, active("Torbox", torboxActive))
            val alldebrid = hoster("Alldebrid", TestHosters.alldebrid(mockk()).getPrio(), Alldebrid.UNLIMITED_TRAFFIC_MB)
            every { premiumize.getMaximumActiveTransfers() } returns 25
            every { torbox.getMaximumActiveTransfers() } returns 3
            every { torbox.startsCachedWithoutSlot() } returns true
            every { torbox.getSlotsKeptForCached() } returns 1
            every { alldebrid.getMaximumActiveTransfers() } returns 30
            return HosterGateway(listOf(alldebrid, torbox, premiumize)).selectHoster(torrent, emptyList())!!.getName()
        }

        assertThat(select(premiumizeGB = 101)).isEqualTo("Premiumize")
        assertThat(select(premiumizeGB = 100)).isEqualTo("Torbox")
        assertThat(select(premiumizeGB = 100, torboxActive = 3)).isEqualTo("Alldebrid")
        assertThat(select(premiumizeGB = 500, premiumizeActive = 25)).isEqualTo("Torbox")
        // larger than what Premiumize has left
        assertThat(select(premiumizeGB = 101, torrent = uncached.copy(sizeInMB = 110 * 1024.0))).isEqualTo("Torbox")
        // one slot of TorBox stays free for cached ones
        assertThat(select(premiumizeGB = 100, torboxActive = 1)).isEqualTo("Torbox")
        assertThat(select(premiumizeGB = 100, torboxActive = 2)).isEqualTo("Alldebrid")
        // which it takes even without a free slot
        assertThat(select(premiumizeGB = 500, torboxActive = 3, torrent = uncached.copy(cached = listOf("Torbox")))).isEqualTo("Torbox")
        // a cached one still goes to the hoster which has it
        assertThat(select(premiumizeGB = 500, torrent = uncached.copy(cached = listOf("Torbox")))).isEqualTo("Torbox")
    }

    @Test
    fun shouldSelectTheNextHosterOnlyIfItCanStartNow() {
        val first = hoster("First", 1, 500_000.0)
        val second = hoster("Second", 2, 500_000.0, transfers = active("Second", 2))
        val third = hoster("Third", 3, 500_000.0)
        listOf(first, second, third).forEach { every { it.getMaximumActiveTransfers() } returns 2 }
        fun next(vararg tried: String, torrent: SearchHit = small) = HosterGateway(listOf(first, second, third)).selectNextHoster(torrent, emptyList(), tried.toList())

        assertThat(next("First")).isSameAs(third)
        assertThat(next("First", "Third")).isNull()
        assertThat(next("First", "Second", "Third")).isNull()
        // cached elsewhere by now
        assertThat(next("Second", torrent = small.copy(cached = listOf("Third")))).isSameAs(third)
        // without enough traffic
        assertThat(next("First", torrent = small.copy(sizeInMB = 600_000.0))).isNull()
    }

    @Test
    fun shouldPreferTorboxToAlldebridIfBothAreEqual() {
        val alldebridPrio = TestHosters.alldebrid(mockk()).getPrio()
        val torboxPrio = Torbox(mockk(), { "key" }).getPrio()
        val alldebrid = hoster("Alldebrid", alldebridPrio, 1000.0)
        val torbox = hoster("Torbox", torboxPrio, 1000.0)
        val gateway = HosterGateway(listOf(alldebrid, torbox))

        assertThat(gateway.selectHoster(small.copy(seeder = 5), emptyList())).isSameAs(torbox)
        assertThat(gateway.selectHoster(small.copy(seeder = 0, cached = listOf("Alldebrid", "Torbox")), emptyList())).isSameAs(torbox)
        // not equal: only Alldebrid has it cached
        assertThat(gateway.selectHoster(small.copy(seeder = 5, cached = listOf("Alldebrid")), emptyList())).isSameAs(alldebrid)
    }

    @Test
    fun shouldSelectTheHosterWithTheMostTrafficIfNoneHasEnough() {
        val first = hoster("First", 1, 0.0)
        val second = hoster("Second", 2, 50.0)

        assertThat(HosterGateway(listOf(second, first)).selectHoster(small, emptyList())).isSameAs(second)
        assertThat(HosterGateway(listOf(second, first)).getRemainingTrafficInMB()).isEqualTo(50.0)
    }

    @Test
    fun shouldSendATorrentOnlyToAHosterWhichTakesItsSize() {
        val big = small.copy(sizeInMB = 300_000.0)
        val first = hoster("First", 1, 1_000_000.0, maxSizeInMB = 200_000)
        val second = hoster("Second", 2, 500_000.0)
        val gateway = HosterGateway(listOf(first, second))

        assertThat(gateway.selectHoster(big, emptyList())).isSameAs(second)
        assertThat(gateway.selectHoster(small, emptyList())).isSameAs(first)
        assertThat(gateway.selectHoster(big.copy(cached = listOf("First"), seeder = 0), emptyList())).isNull()
        assertThat(gateway.selectHoster(big.copy(cached = listOf("First", "Second"), seeder = 0), emptyList())).isSameAs(second)
        // a torrent of unknown size fits everywhere
        assertThat(gateway.selectHoster(small.copy(sizeInMB = 0.0), emptyList())).isSameAs(first)
        assertThat(HosterGateway(listOf(hoster("Tiny", 1, 1_000_000.0, maxSizeInMB = 10))).selectHoster(small, emptyList())).isNull()
    }

    @Test
    fun shouldSelectAHosterWithAFreeActiveSlotFirst() {
        val cachingButFull = hoster("First", 1, 900_000.0, transfers = active("First", 25))
        val free = hoster("Second", 2, 100_000.0)
        every { cachingButFull.getMaximumActiveTransfers() } returns 25
        every { free.getMaximumActiveTransfers() } returns 30
        val gateway = HosterGateway(listOf(cachingButFull, free))

        assertThat(gateway.selectHoster(small.copy(seeder = 5, cached = listOf("First")), emptyList())).isSameAs(free)
        // without seeders only the caching hoster can take it, it waits for a slot there
        assertThat(gateway.selectHoster(small.copy(seeder = 0, cached = listOf("First")), emptyList())).isSameAs(cachingButFull)

        // boat's transfers which wait to be sent take the slots too: both are full, the one with the most traffic
        val waiting = List(30) { Transfer(source = "Second", transferStatus = TransferStatus.ADDED) }
        gateway.forgetTransfers()
        assertThat(gateway.selectHoster(small.copy(seeder = 5), waiting)).isSameAs(cachingButFull)
    }

    @Test
    fun shouldCountOnlyTheTorrentsAHosterStillWorksOnAgainstItsSlots() {
        val failedAndFinished = listOf(TransferStatus.ERROR, TransferStatus.UPLOAD_TO_DRIVE_FAILED, TransferStatus.READY_TO_BE_DOWNLOADED,
            TransferStatus.UNKNOWN, TransferStatus.NONE).flatMap { status ->
            List(10) { i -> HosterTransfer(source = "First", remoteId = "$status-$i", remoteTransferStatus = status) }
        }
        val first = hoster("First", 1, 900_000.0, transfers = failedAndFinished + active("First", 22))
        every { first.getMaximumActiveTransfers() } returns 25

        assertThat(HosterGateway(listOf(first)).freeActiveSlots(emptyList())).isEqualTo(3)
        // boat's transfer which waits to be sent takes a slot too
        assertThat(HosterGateway(listOf(first)).freeActiveSlots(listOf(Transfer(source = "First", transferStatus = TransferStatus.ADDED))))
            .isEqualTo(2)
    }

    @Test
    fun shouldAddUpTheFreeSlotsOfAllHosters() {
        val full = hoster("First", 1, 900_000.0, transfers = active("First", 26))
        val free = hoster("Second", 2, 100_000.0, transfers = active("Second", 28))
        every { full.getMaximumActiveTransfers() } returns 25
        every { free.getMaximumActiveTransfers() } returns 30

        assertThat(HosterGateway(listOf(full, free)).freeActiveSlots(emptyList())).isEqualTo(2)
        assertThat(HosterGateway(listOf(full)).freeActiveSlots(emptyList())).isEqualTo(0)
    }

    @Test
    fun shouldNotKnowTheFreeSlotsIfTheHostersCantBeAsked() {
        val failing = hoster("First", 1, 900_000.0)
        every { failing.getTransfers() } throws java.io.IOException("offline")

        assertThat(HosterGateway(listOf(failing)).freeActiveSlots(emptyList())).isNull()
    }

    @Test
    fun shouldNotAskAnyHosterForTheTransferOfAnUnknownOne() {
        val known = hoster("Known", 1, 0.0)
        val gateway = HosterGateway(listOf(known))
        val unknown = HosterTransfer(source = "Unknown", remoteId = "r-1")

        assertThat(gateway.getFiles(unknown)).isEmpty()
        gateway.delete(unknown)
        assertThat(gateway.findHosterTransfer(Transfer(source = "Unknown", remoteId = "r-1"))).isNull()

        verify(exactly = 0) { known.getFiles(any()); known.delete(any()); known.getTransfers() }
    }

    @Test
    fun shouldDeleteAtItsHosterAndAskForTheTransfersAgain() {
        val listed = HosterTransfer(source = "Known", remoteId = "r-1")
        val known = hoster("Known", 1, 0.0, listOf(listed))
        val gateway = HosterGateway(listOf(known))
        assertThat(gateway.hosterTransfers).containsExactly(listed)

        gateway.delete(listed)

        verify { known.delete(listed) }
        assertThat(gateway.hosterTransfers).containsExactly(listed)
        verify(exactly = 2) { known.getTransfers() }
    }

    @Test
    fun shouldAskEachHosterForTheSizesOfItsOwnTransfers() {
        val first = HosterTransfer(source = "First", remoteId = "r-1")
        val second = HosterTransfer(source = "Second", remoteId = "r-2", size = "2.00 GiB")
        val firstHoster = hoster("First", 1, 0.0, listOf(first))
        val secondHoster = hoster("Second", 2, 0.0, listOf(second))
        every { firstHoster.withSizes(listOf(first)) } returns listOf(first.copy(size = "1.00 GiB"))
        every { secondHoster.withSizes(listOf(second)) } returns listOf(second)

        assertThat(HosterGateway(listOf(firstHoster, secondHoster)).hosterTransfersWithSizes().map { it.size }).containsExactly("1.00 GiB", "2.00 GiB")
    }

    @Test
    fun shouldFindTheTransferAtItsHosterByItsIdOrItsHash() {
        val byId = HosterTransfer(source = "Known", remoteId = "r-1", magnetUri = "magnet:?xt=urn:btih:" + "1".repeat(40))
        val byHash = HosterTransfer(source = "Known", remoteId = "r-2", magnetUri = "magnet:?xt=urn:btih:$hash")
        val gateway = HosterGateway(listOf(hoster("Known", 1, 0.0, listOf(byId, byHash))))

        assertThat(gateway.findHosterTransfer(Transfer(source = "Known", remoteId = "r-1"))).isEqualTo(byId)
        assertThat(gateway.findHosterTransfer(Transfer(source = "Known", remoteId = null, uri = "magnet:?xt=urn:btih:$hash"))).isEqualTo(byHash)
        assertThat(gateway.findHosterTransfer(Transfer(source = "Known", remoteId = "", uri = "magnet:?xt=urn:btih:$hash"))).isEqualTo(byHash)
        // a direct download url has no hash
        assertThat(gateway.findHosterTransfer(Transfer(source = "Known", remoteId = "r-9", uri = "https://example.org/file.mkv"))).isNull()
    }
}

package boat.hoster

import boat.search.SearchHit
import boat.transfer.Transfer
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

    @Test
    fun shouldTakeACachedTorrentOnlyAtACachingHosterWithTrafficForIt() {
        val gateway = HosterGateway(listOf(hoster("First", 1, 50.0), hoster("Second", 2, 500.0)))

        assertThat(gateway.canTakeCached(small)).isFalse()
        assertThat(gateway.canTakeCached(small.copy(cached = listOf("First")))).isFalse()
        assertThat(gateway.canTakeCached(small.copy(cached = listOf("First", "Second")))).isTrue()
        assertThat(gateway.cachedHosterWithTrafficFor(small.copy(cached = listOf("First", "Second")), 0.0)!!.getName()).isEqualTo("Second")
        assertThat(gateway.cachedHosterWithTrafficFor(small.copy(cached = listOf("Second")), 1000.0)).isNull()
    }

    @Test
    fun shouldSelectTheHosterByPrioAmongThoseWithTrafficOrAmongAllIfNoneHasAny() {
        val first = hoster("First", 1, 0.0)
        val second = hoster("Second", 2, 0.0)

        assertThat(HosterGateway(listOf(second, first)).selectHosterByPrio(small)).isSameAs(first)
        assertThat(HosterGateway(listOf(second, first)).hosterWithTheMostTraffic(SearchHit("x"))).isIn(first, second)

        val withTraffic = hoster("Second", 2, 100_000.0)
        val gateway = HosterGateway(listOf(first, withTraffic))
        assertThat(gateway.selectHosterByPrio(small)).isSameAs(withTraffic)
        assertThat(gateway.hosterWithTheMostTraffic(SearchHit("x"))).isSameAs(withTraffic)
        assertThat(gateway.getRemainingTrafficInMB()).isEqualTo(100_000.0)
    }

    @Test
    fun shouldSendATorrentOnlyToAHosterWhichTakesItsSize() {
        val big = small.copy(sizeInMB = 300_000.0)
        val first = hoster("First", 1, 1_000_000.0, maxSizeInMB = 200_000)
        val second = hoster("Second", 2, 500_000.0)
        val gateway = HosterGateway(listOf(first, second))

        assertThat(gateway.selectHosterByPrio(big)).isSameAs(second)
        assertThat(gateway.selectHosterByPrio(small)).isSameAs(first)
        assertThat(gateway.hosterWithTheMostTraffic(big)).isSameAs(second)
        assertThat(gateway.hosterWithTheMostTraffic(small)).isSameAs(first)
        assertThat(gateway.cachedHosterWithTrafficFor(big.copy(cached = listOf("First")), 0.0)).isNull()
        assertThat(gateway.cachedHosterWithTrafficFor(big.copy(cached = listOf("First", "Second")), 0.0)).isSameAs(second)
        // a torrent of unknown size fits everywhere
        assertThat(gateway.selectHosterByPrio(small.copy(sizeInMB = 0.0))).isSameAs(first)
    }

    @Test
    fun shouldStillSelectAHosterByPrioIfNoneTakesTheSize() {
        val first = hoster("First", 1, 1_000_000.0, maxSizeInMB = 10)
        val second = hoster("Second", 2, 1_000_000.0, maxSizeInMB = 10)
        val gateway = HosterGateway(listOf(second, first))

        assertThat(gateway.selectHosterByPrio(small)).isSameAs(first)
        assertThat(gateway.hosterWithTheMostTraffic(small)).isNull()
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

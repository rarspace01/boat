package boat.hoster

import boat.releases.ReleaseNames
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class HosterLimitProbeTest {

    /** A hoster which takes [limit] active transfers and holds one ready and one active real transfer. */
    private class FakeHoster(private val limit: Int, private val failDeleteOf: String? = null) : MultifileHoster {
        val held = mutableListOf(
            HosterTransfer(source = "Fake", name = "real ready", remoteId = "r1", remoteTransferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
            HosterTransfer(source = "Fake", name = "real active", remoteId = "r2", remoteTransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER),
        )
        private var nextId = 0

        override fun addToDownloadQueue(uri: String): AddTransferResult {
            if (held.count { it.remoteTransferStatus != TransferStatus.READY_TO_BE_DOWNLOADED } >= limit) {
                return AddTransferResult("""{"status":"error","message":"account_limit_reached"}""")
            }
            val id = "d${nextId++}"
            val hash = uri.substringAfter("btih:").substringBefore('&')
            held += HosterTransfer(
                source = "Fake", name = "dummy", remoteId = id, magnetUri = ReleaseNames.buildMagnetUriFromHash(hash, "dummy"),
                remoteTransferStatus = TransferStatus.ADDED_TO_MULTIHOSTER,
            )
            return AddTransferResult("""{"status":"success","id":"$id"}""", id)
        }

        override fun getTransfers(): List<HosterTransfer> = held.toList()
        override fun delete(transfer: HosterTransfer) {
            if (transfer.remoteId != failDeleteOf) held.removeIf { it.remoteId == transfer.remoteId }
        }
        override fun getFiles(torrent: HosterTransfer) = emptyList<boat.core.TorrentFile>()
        override fun getRemainingTrafficInMB() = 0.0
        override fun getMaximumActiveTransfers() = limit
        override fun getPrio() = 1
        override fun getName() = "Fake"
        override fun toString() = getName()
        override fun cachedTorrentIds(torrents: List<boat.search.SearchHit>) = emptySet<String>()
    }

    private fun probeOf(hoster: FakeHoster): HosterLimitProbe {
        val gateway: HosterGateway = mockk(relaxed = true)
        every { gateway.multifileHosterList } returns listOf(hoster)
        return HosterLimitProbe(gateway, inBackground = { it() })
    }

    @Test
    fun `should count the dummies up to the refusal and delete them again`() {
        val hoster = FakeHoster(limit = 5)
        val probe = probeOf(hoster)

        assertThat(probe.start("Fake", 40)).isTrue()

        val result = (probe.state as HosterLimitProbe.State.Done).result
        assertThat(result.activeBefore).isEqualTo(1)
        assertThat(result.added).isEqualTo(4)
        assertThat(result.activeLimit).isEqualTo(5)
        assertThat(result.refusal).contains("account_limit_reached")
        assertThat(result.leftOver).isEmpty()
        assertThat(hoster.held.map { it.remoteId }).containsExactly("r1", "r2")
    }

    @Test
    fun `should stop at the maximum without a refusal`() {
        val hoster = FakeHoster(limit = 50)

        val result = probeOf(hoster).probe(hoster, 3).let { (it as HosterLimitProbe.State.Done).result }

        assertThat(result.added).isEqualTo(3)
        assertThat(result.refusal).isNull()
        assertThat(hoster.held).hasSize(2)
    }

    @Test
    fun `should name the dummies it couldn't delete`() {
        val hoster = FakeHoster(limit = 3, failDeleteOf = "d0")

        val result = probeOf(hoster).probe(hoster, 10).let { (it as HosterLimitProbe.State.Done).result }

        assertThat(result.leftOver).containsExactly("d0")
    }

    @Test
    fun `should not start for an unknown hoster`() {
        assertThat(probeOf(FakeHoster(limit = 1)).start("Other", 5)).isFalse()
    }
}

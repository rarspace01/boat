package boat.hoster

import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TorrentMapperTest {

    @Test
    fun shouldMapRemoteStatusCodes() {
        assertThat(TorrentMapper.mapRemoteStatus(0)).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)
        assertThat(TorrentMapper.mapRemoteStatus(1)).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(TorrentMapper.mapRemoteStatus(2)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
        assertThat(TorrentMapper.mapRemoteStatus(3)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
        assertThat(TorrentMapper.mapRemoteStatus(4)).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        (5..15).forEach { assertThat(TorrentMapper.mapRemoteStatus(it)).isEqualTo(TransferStatus.ERROR) }
    }

    @Test
    fun shouldMapUnknownRemoteStatusCodes() {
        assertThat(TorrentMapper.mapRemoteStatus(-1)).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(TorrentMapper.mapRemoteStatus(16)).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(TorrentMapper.mapRemoteStatus(null as Int?)).isEqualTo(TransferStatus.UNKNOWN)
    }

    @Test
    fun shouldMapRemoteStatusTexts() {
        mapOf(
            "waiting" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "queued" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "running" to TransferStatus.DOWNLOADING_TO_MULTIHOSTER,
            "finished" to TransferStatus.READY_TO_BE_DOWNLOADED,
            "seeding" to TransferStatus.READY_TO_BE_DOWNLOADED,
            "deleted" to TransferStatus.DELETED,
            "banned" to TransferStatus.ERROR,
            "error" to TransferStatus.ERROR,
            "timeout" to TransferStatus.ERROR,
        ).forEach { (status, expected) -> assertThat(TorrentMapper.mapRemoteStatus(status)).`as`(status).isEqualTo(expected) }
    }

    @Test
    fun shouldMapUnknownRemoteStatusTexts() {
        assertThat(TorrentMapper.mapRemoteStatus("something new")).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(TorrentMapper.mapRemoteStatus("")).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(TorrentMapper.mapRemoteStatus(null as String?)).isEqualTo(TransferStatus.UNKNOWN)
    }
}

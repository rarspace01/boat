package boat.hoster

import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class HosterStatusTest {

    @Test
    fun shouldMapRemoteStatusCodes() {
        assertThat(HosterStatus.of(0)).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)
        assertThat(HosterStatus.of(1)).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(HosterStatus.of(2)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
        assertThat(HosterStatus.of(3)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
        assertThat(HosterStatus.of(4)).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        (5..15).forEach { assertThat(HosterStatus.of(it)).isEqualTo(TransferStatus.ERROR) }
    }

    @Test
    fun shouldMapUnknownRemoteStatusCodes() {
        assertThat(HosterStatus.of(-1)).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(HosterStatus.of(16)).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(HosterStatus.of(null as Int?)).isEqualTo(TransferStatus.UNKNOWN)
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
        ).forEach { (status, expected) -> assertThat(HosterStatus.of(status)).`as`(status).isEqualTo(expected) }
    }

    @Test
    fun shouldMapUnknownRemoteStatusTexts() {
        assertThat(HosterStatus.of("something new")).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(HosterStatus.of("")).isEqualTo(TransferStatus.UNKNOWN)
        assertThat(HosterStatus.of(null as String?)).isEqualTo(TransferStatus.UNKNOWN)
    }

    @Test
    fun shouldMapTorboxStates() {
        mapOf(
            "metaDL" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "checkingResumeData" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "queuedDL" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "paused" to TransferStatus.ADDED_TO_MULTIHOSTER,
            "downloading" to TransferStatus.DOWNLOADING_TO_MULTIHOSTER,
            "stalled (no seeds)" to TransferStatus.DOWNLOADING_TO_MULTIHOSTER,
            "uploading" to TransferStatus.UPLOADING_TO_MULTIHOSTER,
            "completed" to TransferStatus.UPLOADING_TO_MULTIHOSTER,
            "error" to TransferStatus.ERROR,
            "missingFiles" to TransferStatus.ERROR,
            "something new" to TransferStatus.UNKNOWN,
        ).forEach { (state, expected) -> assertThat(HosterStatus.ofTorbox(state, false, false)).`as`(state).isEqualTo(expected) }
    }

    @Test
    fun shouldTakeATorboxTorrentAsReadyOnlyWhenItsFilesArePresent() {
        assertThat(HosterStatus.ofTorbox("completed", true, true)).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(HosterStatus.ofTorbox("cached", true, true)).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        // finished, but not yet on the servers TorBox downloads from
        assertThat(HosterStatus.ofTorbox("completed", true, false)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
        assertThat(HosterStatus.ofTorbox(null, true, false)).isEqualTo(TransferStatus.UPLOADING_TO_MULTIHOSTER)
    }
}

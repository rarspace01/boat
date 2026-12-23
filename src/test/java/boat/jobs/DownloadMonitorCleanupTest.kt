package boat.jobs

import boat.transfer.Transfer
import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

internal class DownloadMonitorCleanupTest {

    private val now = Instant.now()

    private fun transfer(status: TransferStatus, ageInDays: Long) =
        Transfer(transferStatus = status, updated = now.minus(ageInDays, ChronoUnit.DAYS).minusSeconds(60))

    private fun isObsolete(transfer: Transfer, atHoster: Boolean? = null) = boat.download.TransferCleanup.isTransferObsolete(transfer, atHoster, now)

    @Test
    fun shouldKeepTransfersWithErrorsVisibleForADay() {
        val errorSince = now.minus(23, ChronoUnit.HOURS)
        assertThat(isObsolete(Transfer(transferStatus = TransferStatus.ERROR, errorSince = errorSince))).isFalse
        // without a time of the error, the time of its last change counts
        assertThat(isObsolete(transfer(TransferStatus.ERROR, 0))).isFalse
    }

    @Test
    fun shouldDeleteTransfersWithErrorsAfterADay() {
        val errorSince = now.minus(25, ChronoUnit.HOURS)
        assertThat(isObsolete(Transfer(transferStatus = TransferStatus.ERROR, errorSince = errorSince, updated = now))).isTrue
        assertThat(isObsolete(transfer(TransferStatus.ERROR, 2))).isTrue
    }

    @Test
    fun shouldDeleteTransfersWhoseTorrentIsGoneFromTheHosterAfterADay() {
        assertThat(isObsolete(transfer(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 0), atHoster = false)).isFalse
        assertThat(isObsolete(transfer(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 1), atHoster = false)).isTrue
        assertThat(isObsolete(transfer(TransferStatus.READY_TO_BE_DOWNLOADED, 1), atHoster = false)).isTrue
    }

    @Test
    fun shouldKeepTransfersWaitingForTrafficLonger() {
        assertThat(isObsolete(transfer(TransferStatus.ADDED, 3))).isFalse
        assertThat(isObsolete(transfer(TransferStatus.ADDED, 7))).isTrue
    }

    @Test
    fun shouldDeleteADownloadAtTheHosterWhichStalled() {
        assertThat(isObsolete(transfer(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 2), atHoster = true)).isFalse
        assertThat(isObsolete(transfer(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 3), atHoster = true)).isTrue
    }

    @Test
    fun shouldKeepAFinishedTorrentAtTheHosterAsLongAsItWaitsForTrafficOrSpace() {
        assertThat(isObsolete(transfer(TransferStatus.READY_TO_BE_DOWNLOADED, 30), atHoster = true)).isFalse
        assertThat(isObsolete(transfer(TransferStatus.WAITING_FOR_TRAFFIC, 30), atHoster = true)).isFalse
    }

    @Test
    fun shouldNotDeleteTransfersWhenItIsUnknownWhatTheHosterHas() {
        assertThat(isObsolete(transfer(TransferStatus.READY_TO_BE_DOWNLOADED, 30), atHoster = null)).isFalse
        assertThat(isObsolete(transfer(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 30), atHoster = null)).isFalse
    }

    @Test
    fun shouldKeepAFailedUploadForAWeekToRestartIt() {
        assertThat(isObsolete(transfer(TransferStatus.UPLOAD_TO_DRIVE_FAILED, 6), atHoster = true)).isFalse
        assertThat(isObsolete(transfer(TransferStatus.UPLOAD_TO_DRIVE_FAILED, 7), atHoster = true)).isTrue
    }

    @Test
    fun shouldDeleteADownloadWithoutProgressEvenIfItsSpeedChanges() {
        val stalled = Transfer(transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, updated = now, progressedAt = now.minusSeconds(4 * 24 * 3600))
        assertThat(isObsolete(stalled, atHoster = true)).isTrue
        // finished long after it was added, the hoster doesn't tell its status for once
        assertThat(isObsolete(stalled.copy(transferStatus = TransferStatus.UNKNOWN), atHoster = true)).isFalse
    }
}

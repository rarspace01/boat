package boat.transfer

import boat.transfer.TransferLifecycle.MAX_ADD_TO_HOSTER_RETRIES
import boat.transfer.TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES
import boat.transfer.TransferLifecycle.acceptedByHoster
import boat.transfer.TransferLifecycle.addedTwice
import boat.transfer.TransferLifecycle.isAllowed
import boat.transfer.TransferLifecycle.moveTo
import boat.transfer.TransferLifecycle.rejectedByHoster
import boat.transfer.TransferLifecycle.restart
import boat.transfer.TransferLifecycle.syncedWithHoster
import boat.transfer.TransferLifecycle.trafficIsBack
import boat.transfer.TransferLifecycle.uploadFailed
import boat.transfer.TransferLifecycle.uploadInterrupted
import boat.transfer.TransferLifecycle.uploading
import boat.transfer.TransferLifecycle.waitForTraffic
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

internal class TransferLifecycleTest {

    private fun transfer(status: TransferStatus) = Transfer(
        hosterName = "Etifan", remoteId = "remote-1", source = "Premiumize", transferStatus = status,
        progressInPercentage = 0.5, eta = Duration.ofMinutes(3), speedBytesPerSecond = 1000,
    )

    @Test
    fun shouldKnowWhereEveryStatusMayGo() {
        assertThat(TransferLifecycle.TRANSITIONS.keys).containsExactlyInAnyOrder(*TransferStatus.entries.toTypedArray())
        // the happy path
        listOf(
            TransferStatus.NONE, TransferStatus.ADDED, TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.DOWNLOADING_TO_MULTIHOSTER,
            TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.UPLOADING_TO_DRIVE,
        ).zipWithNext().forEach { (from, to) -> assertThat(isAllowed(from, to)).describedAs("$from -> $to").isTrue() }
    }

    @Test
    fun shouldOnlyLeaveARunningUploadByItsEnd() {
        val allowed = TransferStatus.entries.filter { isAllowed(TransferStatus.UPLOADING_TO_DRIVE, it) }

        assertThat(allowed).containsExactlyInAnyOrder(
            TransferStatus.UPLOADING_TO_DRIVE, TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.UPLOAD_TO_DRIVE_FAILED,
            TransferStatus.WAITING_FOR_TRAFFIC,
        )
    }

    @Test
    fun shouldLeaveAFailedUploadOnlyByARestart() {
        assertThat(TransferStatus.entries.filter { isAllowed(TransferStatus.UPLOAD_TO_DRIVE_FAILED, it) }).containsExactlyInAnyOrder(
            TransferStatus.UPLOAD_TO_DRIVE_FAILED, TransferStatus.ADDED, TransferStatus.READY_TO_BE_DOWNLOADED,
        )
    }

    @Test
    fun shouldAllowARestartFromEveryStatusButARunningUpload() {
        TransferStatus.entries.filter { it != TransferStatus.UPLOADING_TO_DRIVE && it != TransferStatus.NONE }.forEach { status ->
            assertThat(isAllowed(status, TransferStatus.ADDED)).describedAs("$status").isTrue()
            assertThat(isAllowed(status, TransferStatus.READY_TO_BE_DOWNLOADED)).describedAs("$status").isTrue()
        }
    }

    @Test
    fun shouldStillChangeAnUnexpectedStatus() {
        // the hoster has the last word, the change is only logged
        val transfer = transfer(TransferStatus.UPLOADING_TO_DRIVE)

        transfer.moveTo(TransferStatus.ADDED)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
    }

    @Test
    fun shouldRememberSinceWhenATransferIsInError() {
        val first = Instant.parse("2026-12-01T10:00:00Z")
        val transfer = transfer(TransferStatus.ADDED)

        transfer.moveTo(TransferStatus.ERROR, first)
        transfer.moveTo(TransferStatus.ERROR, first.plusSeconds(3600))
        assertThat(transfer.errorSince).isEqualTo(first)

        transfer.moveTo(TransferStatus.ADDED, first.plusSeconds(7200))
        assertThat(transfer.errorSince).isNull()
    }

    @Test
    fun shouldResetTheRejectionsWhenTheHosterAccepts() {
        val transfer = transfer(TransferStatus.SERVER_ERROR).apply { failedAddsToHoster = 3; remoteId = null }

        transfer.acceptedByHoster("remote-9")

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)
        assertThat(transfer.remoteId).isEqualTo("remote-9")
        assertThat(transfer.failedAddsToHoster).isZero()
    }

    @Test
    fun shouldRetryARejectedTransferAndGiveUpAfterTheLastRetry() {
        val transfer = transfer(TransferStatus.ADDED).apply { feedbackMessage = "error: busy" }

        repeat(MAX_ADD_TO_HOSTER_RETRIES) {
            assertThat(transfer.rejectedByHoster()).isFalse()
            assertThat(transfer.transferStatus).isEqualTo(TransferStatus.SERVER_ERROR)
        }
        assertThat(transfer.rejectedByHoster()).isTrue()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
        assertThat(transfer.errorSince).isNotNull()
        assertThat(transfer.feedbackMessage).isEqualTo("error: busy, rejected by the hoster ${MAX_ADD_TO_HOSTER_RETRIES + 1} times, gave up")
    }

    @Test
    fun shouldBeAnErrorWhenAddedTwice() {
        val transfer = transfer(TransferStatus.ADDED)

        transfer.addedTwice()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
        assertThat(transfer.errorSince).isNotNull()
    }

    @Test
    fun shouldTakeWhatTheHosterSays() {
        val transfer = transfer(TransferStatus.ADDED_TO_MULTIHOSTER)

        transfer.syncedWithHoster(TransferStatus.DOWNLOADING_TO_MULTIHOSTER, 0.25, Duration.ofHours(1), 5000, "remote-2")

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        assertThat(transfer.progressInPercentage).isEqualTo(0.25)
        assertThat(transfer.eta).isEqualTo(Duration.ofHours(1))
        assertThat(transfer.speedBytesPerSecond).isEqualTo(5000)
        assertThat(transfer.remoteId).isEqualTo("remote-2")
    }

    @Test
    fun shouldShowTheProgressOfTheUpload() {
        val transfer = transfer(TransferStatus.READY_TO_BE_DOWNLOADED)

        transfer.uploading(0.4, Duration.ofMinutes(10), 2000)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOADING_TO_DRIVE)
        assertThat(transfer.progressInPercentage).isEqualTo(0.4)
    }

    @Test
    fun shouldRetryAFailedUploadAndThenKeepTheFilesAtTheHoster() {
        val transfer = transfer(TransferStatus.UPLOADING_TO_DRIVE)

        repeat(MAX_UPLOAD_TO_DRIVE_RETRIES) { retry ->
            assertThat(transfer.uploadFailed("upload to drive failed")).isFalse()
            assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
            assertThat(transfer.feedbackMessage).isEqualTo("upload to drive failed, retry ${retry + 1}/$MAX_UPLOAD_TO_DRIVE_RETRIES")
            assertThat(transfer.progressInPercentage).isZero()
            transfer.uploading(0.1, Duration.ZERO, 0)
        }
        assertThat(transfer.uploadFailed("upload to drive failed")).isTrue()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(transfer.failedUploadsToDrive).isEqualTo(MAX_UPLOAD_TO_DRIVE_RETRIES + 1)
        assertThat(transfer.feedbackMessage).isEqualTo("upload to drive failed 3 times, files kept on the multifilehoster")
        assertThat(transfer.speedBytesPerSecond).isZero()
    }

    @Test
    fun shouldWaitForTrafficWhateverTheHosterSaysOfTheFinishedTorrent() {
        val transfer = transfer(TransferStatus.UPLOADING_TO_DRIVE).apply { failedUploadsToDrive = 1 }

        transfer.waitForTraffic()
        transfer.syncedWithHoster(TransferStatus.READY_TO_BE_DOWNLOADED, 1.0, Duration.ZERO, 0, "remote-1")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.WAITING_FOR_TRAFFIC)
        assertThat(transfer.failedUploadsToDrive).isEqualTo(1)

        transfer.trafficIsBack()
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)

        transfer.waitForTraffic()
        transfer.syncedWithHoster(TransferStatus.DELETED, 0.0, Duration.ZERO, 0, "remote-1")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.DELETED)
    }

    @Test
    fun shouldUploadAnInterruptedUploadAgain() {
        val transfer = transfer(TransferStatus.UPLOADING_TO_DRIVE)

        transfer.uploadInterrupted()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(transfer.progressInPercentage).isZero()
        assertThat(transfer.eta).isEqualTo(Duration.ZERO)
        assertThat(transfer.feedbackMessage).isEqualTo("upload interrupted by a restart")
    }

    @Test
    fun shouldUploadAgainOnARestartWhileTheHosterHasTheFiles() {
        val transfer = transfer(TransferStatus.UPLOAD_TO_DRIVE_FAILED).apply { failedUploadsToDrive = 3; failedAddsToHoster = 1 }

        transfer.restart(filesAtHoster = true)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(transfer.remoteId).isEqualTo("remote-1")
        assertThat(transfer.failedUploadsToDrive).isZero()
        assertThat(transfer.failedAddsToHoster).isZero()
        assertThat(transfer.progressInPercentage).isZero()
    }

    @Test
    fun shouldAddAgainOnARestartWhenTheHosterHasNoFiles() {
        val transfer = transfer(TransferStatus.ERROR).apply { errorSince = Instant.now() }

        transfer.restart(filesAtHoster = false)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(transfer.remoteId).isNull()
        assertThat(transfer.errorSince).isNull()
    }
}

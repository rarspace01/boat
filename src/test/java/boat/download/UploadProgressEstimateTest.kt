package boat.download

import boat.core.TorrentFile
import boat.library.RcloneProgress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** The estimates for files whose size the hoster doesn't tell, and those of a status without a tracker. */
internal class UploadProgressEstimateTest {

    private fun file(name: String, megabytes: Long) = TorrentFile(id = name, name = name, filesize = megabytes * 1024L * 1024L, url = "https://cdn.example/$name")

    private val start = Instant.parse("2026-01-01T00:00:00Z")

    @Test
    fun shouldShowNothingForATransferWithoutFiles() {
        val tracker = UploadProgress.Tracker(emptyList())

        assertThat(tracker.progressInPercentage()).isEqualTo(0.0)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ZERO)
        assertThat(tracker.speedBytesPerSecond()).isZero()
        assertThat(UploadProgress.getUploadDuration(emptyList(), 0, start)).isEqualTo(Duration.ZERO)
    }

    @Test
    fun shouldEstimateFilesOfUnknownSizeByTheTimePerFile() {
        var now = start
        val tracker = UploadProgress.Tracker(listOf(file("a.mkv", 0), file("b.mkv", 0), file("c.mkv", 0))) { now }

        // nothing measured yet, no estimate
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ZERO)
        tracker.startFile(0)
        now = now.plusSeconds(10)
        tracker.finishFile(0)
        tracker.startFile(1)
        tracker.finishFile(1, skipped = true)

        assertThat(tracker.progressInPercentage()).isEqualTo(2.0 / 3.0)
        // a skipped file takes no time, the one uploaded 10 s
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(10))
    }

    @Test
    fun shouldTakeTheEtaOfRcloneForTheLastFileOfUnknownSize() {
        val tracker = UploadProgress.Tracker(listOf(file("a.mkv", 0)))
        tracker.startFile(0)

        tracker.onFileProgress(0, RcloneProgress.SKIPPED)
        assertThat(tracker.progressInPercentage()).isEqualTo(0.0)

        tracker.onFileProgress(0, RcloneProgress(transferredBytes = 25, totalBytes = 100, speedBytesPerSecond = 5, eta = Duration.ofSeconds(15)))
        assertThat(tracker.progressInPercentage()).isEqualTo(0.25)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(15))
        assertThat(tracker.speedBytesPerSecond()).isEqualTo(5)

        // rclone doesn't know the total either
        tracker.onFileProgress(0, RcloneProgress(transferredBytes = 40, totalBytes = 0, speedBytesPerSecond = 0))
        assertThat(tracker.progressInPercentage()).isEqualTo(1.0)
        assertThat(tracker.speedBytesPerSecond()).isEqualTo(5)
    }

    @Test
    fun shouldEstimateTheStatusFromTheBytesUploadedSinceTheStart() {
        val files = listOf(file("a.mkv", 100), file("b.mkv", 100))
        val tenSecondsAgo = Instant.now().minusSeconds(10)

        // 100 MiB in 10 s, the other 100 MiB take as long
        assertThat(UploadProgress.getUploadDuration(files, 1, tenSecondsAgo).seconds).isBetween(9L, 11L)
        // not measured yet: 10 MiB/s
        assertThat(UploadProgress.getUploadDuration(files, 0, tenSecondsAgo)).isEqualTo(Duration.ofSeconds(20))
        assertThat(UploadProgress.getUploadDuration(files, 1, null)).isEqualTo(Duration.ofSeconds(10))
        assertThat(UploadProgress.getUploadDuration(files, 1, Instant.now())).isEqualTo(Duration.ofSeconds(10))
        assertThat(UploadProgress.getUploadDuration(listOf(file("tiny.srt", 0).copy(filesize = 1000), file("a.mkv", 100)), 1, tenSecondsAgo))
            .isEqualTo(Duration.ofSeconds(10))
        assertThat(UploadProgress.getUploadStatusString(files, 0, null)).isEqualTo("Uploading: 0/2 done ETA: 00:00:20")
    }

    @Test
    fun shouldEstimateTheStatusOfFilesOfUnknownSizeByTheTimePerFile() {
        val files = listOf(file("a.mkv", 0), file("b.mkv", 0), file("c.mkv", 0))

        assertThat(UploadProgress.getUploadDuration(files, 1, Instant.now().minusSeconds(30)).seconds).isBetween(59L, 61L)
        assertThat(UploadProgress.getUploadDuration(files, 0, Instant.now().minusSeconds(30))).isEqualTo(Duration.ZERO)
        assertThat(UploadProgress.getUploadDuration(files, 1, null)).isEqualTo(Duration.ZERO)
    }
}

package boat.multifileHoster

import boat.torrent.TorrentFile
import boat.utilities.RcloneProgress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

internal class UploadProgressTest {

    private fun file(name: String, megabytes: Long) = TorrentFile(
        id = name,
        name = name,
        filesize = megabytes * 1024L * 1024L,
        url = "https://cdn.example/$name",
    )

    @Test
    fun shouldEstimateInitialDurationAtTenMebibytesPerSecondAndZeroOnCompletion() {
        val files = listOf(file("movie.mkv", 500))
        val tracker = UploadProgress.Tracker(files)

        assertThat(tracker.progressInPercentage()).isEqualTo(0.0)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(50))
        assertThat(tracker.statusString()).isEqualTo("Uploading: 0/1 done ETA: 00:00:50")

        tracker.startFile(0)
        tracker.finishFile(0)

        assertThat(tracker.progressInPercentage()).isEqualTo(1.0)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ZERO)
        assertThat(tracker.statusString()).isEqualTo("Uploading: 1/1 done ETA: 00:00:00")
        assertThat(UploadProgress.getUploadDuration(files, 1, null)).isEqualTo(Duration.ZERO)
    }

    @Test
    fun shouldUseMeasuredByteRateAndIgnoreTinyFilesAndSkippedFiles() {
        var now = Instant.parse("2026-01-01T00:00:00Z")
        val tinySubtitle = TorrentFile(id = "sub", name = "subtitles.srt", filesize = 2_000L, url = "https://cdn.example/sub.srt")
        val ep1 = file("ep1.mkv", 500)
        val ep2 = file("ep2.mkv", 500)
        val ep3 = file("ep3.mkv", 1000)
        val tracker = UploadProgress.Tracker(listOf(tinySubtitle, ep1, ep2, ep3)) { now }

        // A tiny file taking 1s for HTTP overhead must not skew the speed for the remaining 2000 MiB
        tracker.startFile(0)
        now = now.plusSeconds(1)
        tracker.finishFile(0)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(200))

        // ep1 already exists on the remote and is skipped quickly -> advances progress, keeps speed baseline
        tracker.startFile(1)
        now = now.plusMillis(200)
        tracker.finishFile(1, skipped = true)
        assertThat(tracker.progressInPercentage()).isBetween(0.24, 0.26)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(150))

        // ep2 actually downloads 500 MiB in 10s (50 MiB/s) -> remaining 1000 MiB should estimate 20s
        tracker.startFile(2)
        now = now.plusSeconds(10)
        tracker.finishFile(2)
        assertThat(tracker.progressInPercentage()).isBetween(0.49, 0.51)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(20))

        // Large file finishes before a tiny trailing file -> remaining 0s instead of another full episode duration
        tracker.startFile(3)
        tracker.onFileProgress(3, RcloneProgress(transferredBytes = 900L * 1024 * 1024, speedBytesPerSecond = 50L * 1024 * 1024))
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(2))
        tracker.finishFile(3)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ZERO)
    }

    @Test
    fun shouldFallBackToMeasuredRateWhenRcloneTemporarilyReportsZeroSpeed() {
        var now = Instant.parse("2026-01-01T00:00:00Z")
        val ep1 = file("ep1.mkv", 200)
        val ep2 = file("ep2.mkv", 200)
        val tracker = UploadProgress.Tracker(listOf(ep1, ep2)) { now }

        tracker.startFile(0)
        now = now.plusSeconds(10)
        tracker.finishFile(0) // 20 MiB/s measured

        tracker.startFile(1)
        tracker.onFileProgress(1, RcloneProgress(transferredBytes = 50L * 1024 * 1024, speedBytesPerSecond = 0L, eta = null))
        now = now.plusSeconds(5)

        // 250 MiB transferred in 15s -> 16.67 MiB/s; 150 MiB remaining -> ~9s
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(9))
    }

    @Test
    fun shouldUseRcloneStatsWhenFileSizesAreUnknown() {
        val tracker = UploadProgress.Tracker(listOf(TorrentFile(id = "1", name = "stream.mkv", filesize = 0L, url = "https://cdn.example/s")))
        tracker.startFile(0)
        tracker.onFileProgress(
            0,
            RcloneProgress(
                transferredBytes = 100L * 1024 * 1024,
                totalBytes = 400L * 1024 * 1024,
                speedBytesPerSecond = 20L * 1024 * 1024,
                eta = Duration.ofSeconds(15),
            ),
        )

        assertThat(tracker.progressInPercentage()).isEqualTo(0.25)
        assertThat(tracker.remainingDuration()).isEqualTo(Duration.ofSeconds(15))
    }
}

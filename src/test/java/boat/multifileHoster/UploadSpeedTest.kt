package boat.multifileHoster

import boat.torrent.TorrentFile
import boat.utilities.RcloneProgress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class UploadSpeedTest {

    @Test
    fun shouldKeepTheSpeedBetweenFilesAndDropItAfterTheLast() {
        val tracker = UploadProgress.Tracker(listOf(TorrentFile().apply { filesize = 100 }, TorrentFile().apply { filesize = 100 }))

        tracker.startFile(0)
        assertThat(tracker.speedBytesPerSecond()).isZero()
        tracker.onFileProgress(0, RcloneProgress(transferredBytes = 50, totalBytes = 100, speedBytesPerSecond = 10))
        tracker.finishFile(0)
        tracker.startFile(1)
        assertThat(tracker.speedBytesPerSecond()).isEqualTo(10)
        tracker.finishFile(1)
        assertThat(tracker.speedBytesPerSecond()).isZero()
    }
}

package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SubtitleDownloadQueueTest {

    private fun item(episode: Int, language: String = "en") =
        SubtitleDownloadQueue.Item("Series-Shows/D/Dobi/Dobi.S01E0$episode.mkv", language, episode.toLong(), hearingImpaired = false)

    @Test
    fun `should only queue what is neither queued nor downloaded`() {
        val queue = SubtitleDownloadQueue(null)

        assertThat(queue.add(listOf(item(1), item(2), item(1, "de")))).isEqualTo(3)
        queue.done(item(1), "Dobi.S01E01.en.srt", Instant.EPOCH)

        assertThat(queue.add(listOf(item(1), item(2), item(3)))).isEqualTo(1)
        assertThat(queue.size).isEqualTo(3)
        assertThat(queue.downloaded(item(1).relativePath).map { it.fileName }).containsExactly("Dobi.S01E01.en.srt")
    }

    @Test
    fun `should not queue a synced subtitle again which didn't fit`() {
        val queue = SubtitleDownloadQueue(null)
        val synced = item(1).copy(sync = true)
        queue.add(listOf(synced, item(2).copy(sync = true)))

        queue.rejected(synced, "fits only 12 % after syncing", 0.12, Instant.EPOCH)
        queue.done(item(2).copy(sync = true), "Dobi.S01E02.en.srt", Instant.EPOCH, 0.8)

        assertThat(queue.add(listOf(item(1), item(2)))).isZero()
        assertThat(queue.downloadedCount).isEqualTo(1)
        assertThat(queue.rejectedCount).isEqualTo(1)
        assertThat(queue.downloaded(item(1).relativePath).single().rejected).isEqualTo("fits only 12 % after syncing")
        assertThat(queue.downloaded(item(2).relativePath).single().fit).isEqualTo(0.8)
    }

    @Test
    fun `should put a failing item behind the others`() {
        val queue = SubtitleDownloadQueue(null)
        queue.add(listOf(item(1), item(2)))

        queue.requeue(item(1))

        assertThat(queue.next()).isEqualTo(item(2))
    }

    @Test
    fun `should go on after a restart where it was`(@TempDir base: File) {
        val file = SubtitleDownloadQueue.file(base.path)
        SubtitleDownloadQueue(file).apply {
            add(listOf(item(1), item(2)))
            done(item(1), "Dobi.S01E01.en.srt", Instant.EPOCH)
            resumeAt = Instant.parse("2026-12-21T13:04:16Z")
            resetAt = Instant.parse("2026-12-21T13:03:16Z")
        }

        val queue = SubtitleDownloadQueue(file)

        assertThat(queue.next()).isEqualTo(item(2))
        assertThat(queue.downloadedCount).isEqualTo(1)
        assertThat(queue.resumeAt).isEqualTo(Instant.parse("2026-12-21T13:04:16Z"))
        assertThat(queue.resetAt).isEqualTo(Instant.parse("2026-12-21T13:03:16Z"))
        assertThat(queue.paused).isFalse()
    }

    @Test
    fun `should start empty from a broken file`(@TempDir base: File) {
        val queue = SubtitleDownloadQueue(File(base, SubtitleDownloadQueue.FILE_NAME).apply { writeText("{broken") })

        assertThat(queue.size).isZero()
    }
}

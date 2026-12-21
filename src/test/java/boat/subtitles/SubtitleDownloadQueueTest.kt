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
        val queue = SubtitleDownloadQueue(InMemorySubtitleDownloadStore())

        assertThat(queue.add(listOf(item(1), item(2), item(1, "de")))).isEqualTo(3)
        queue.done(item(1), "Dobi.S01E01.en.srt", Instant.EPOCH)

        assertThat(queue.add(listOf(item(1), item(2), item(3)))).isEqualTo(1)
        assertThat(queue.size).isEqualTo(3)
        assertThat(queue.downloaded(item(1).relativePath).map { it.fileName }).containsExactly("Dobi.S01E01.en.srt")
    }

    @Test
    fun `should not queue a synced subtitle again which didn't fit`() {
        val queue = SubtitleDownloadQueue(InMemorySubtitleDownloadStore())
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
        val queue = SubtitleDownloadQueue(InMemorySubtitleDownloadStore())
        queue.add(listOf(item(1), item(2)))

        queue.requeue(item(1))

        assertThat(queue.next()).isEqualTo(item(2))
    }

    @Test
    fun `should go on after a restart where it was`() {
        val store = InMemorySubtitleDownloadStore()
        SubtitleDownloadQueue(store).apply {
            add(listOf(item(1), item(2), item(3)))
            done(item(1), "Dobi.S01E01.en.srt", Instant.EPOCH)
            requeue(item(2))
            resumeAt = Instant.parse("2026-12-21T13:04:16Z")
            resetAt = Instant.parse("2026-12-21T13:03:16Z")
        }

        val queue = SubtitleDownloadQueue(store)

        assertThat(queue.next()).isEqualTo(item(3))
        assertThat(queue.size).isEqualTo(2)
        assertThat(queue.downloaded(item(1).relativePath).map { it.fileName }).containsExactly("Dobi.S01E01.en.srt")
        assertThat(queue.resumeAt).isEqualTo(Instant.parse("2026-12-21T13:04:16Z"))
        assertThat(queue.resetAt).isEqualTo(Instant.parse("2026-12-21T13:03:16Z"))
        assertThat(queue.paused).isFalse()
    }

    @Test
    fun `should keep the provider and the url of a subtitle of another provider after a restart`() {
        val store = InMemorySubtitleDownloadStore()
        val other = SubtitleDownloadQueue.Item("Series-Shows/D/Dobi/Dobi.S01E01.mkv", "de", null, false, provider = "subvault", url = "https://api.subvault.tv/subtitles/download/a")
        SubtitleDownloadQueue(store).add(listOf(item(2), other))

        val queue = SubtitleDownloadQueue(store)

        assertThat(queue.next { it.provider != null }).isEqualTo(other)
        assertThat(queue.any { it.provider == null }).isTrue()
    }

    @Test
    fun `should queue many subtitles with one write`() {
        val store = InMemorySubtitleDownloadStore()
        val queue = SubtitleDownloadQueue(store)

        queue.add((1..9).map { item(it) } + (1..9).map { item(it, "de") })

        assertThat(store.writes).isEqualTo(1)
        assertThat(store.records).hasSize(18)
    }

    @Test
    fun `should take over the queue of the file it was kept in before, once`(@TempDir base: File) {
        val file = SubtitleDownloadQueue.file(base.path).apply {
            writeText("""{"version":1,"items":[{"relativePath":"Series-Shows/D/Dobi/Dobi.S01E02.mkv","language":"en","fileId":2,"hearingImpaired":false}],
                "downloaded":{"Series-Shows/D/Dobi/Dobi.S01E01.mkv":[{"language":"en","fileName":"Dobi.S01E01.en.srt","at":5}]},
                "resumeAt":1798000000000,"paused":true}""")
        }
        val store = InMemorySubtitleDownloadStore()

        val queue = SubtitleDownloadQueue(store, file)

        assertThat(queue.next()).isEqualTo(item(2))
        assertThat(queue.downloadedCount).isEqualTo(1)
        assertThat(queue.paused).isTrue()
        assertThat(file).doesNotExist()
        assertThat(File(base, SubtitleDownloadQueue.FILE_NAME + ".migrated")).exists()
        // after a restart it comes from the store
        val again = SubtitleDownloadQueue(store, file)
        assertThat(again.size).isEqualTo(1)
        assertThat(again.downloaded("Series-Shows/D/Dobi/Dobi.S01E01.mkv").map { it.fileName }).containsExactly("Dobi.S01E01.en.srt")
    }

    @Test
    fun `should not take over a broken file and go on when MongoDB can't be written`(@TempDir base: File) {
        val broken = File(base, SubtitleDownloadQueue.FILE_NAME).apply { writeText("{broken") }
        val store = InMemorySubtitleDownloadStore()
        val queue = SubtitleDownloadQueue(store, broken)
        assertThat(queue.size).isZero()
        assertThat(broken).exists()

        store.failing = true
        queue.add(listOf(item(1)))

        assertThat(queue.next()).isEqualTo(item(1))
    }
}

package boat.web.admin

import boat.subtitles.InMemoryTranscriptionStore
import boat.subtitles.SubtitleDownloadQueue
import boat.subtitles.SubtitleDownloadService
import boat.subtitles.TranscriptionService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SubtitleQueuesControllerTest {

    @TempDir
    lateinit var library: File

    private val downloads: SubtitleDownloadService = mockk(relaxed = true)
    private val transcriptions by lazy { TranscriptionService(InMemoryTranscriptionStore(), { library }, { true }, Instant::now) }
    private val controller by lazy { SubtitleQueuesController(downloads, transcriptions) }

    @Test
    fun `should show both queues without the videos being read`() {
        every { downloads.queued } returns 2
        every { downloads.downloadedCount } returns 7
        every { downloads.isPaused } returns true
        every { downloads.firstQueued(any()) } returns listOf(
            SubtitleDownloadQueue.Item("Movies/Kebi/Kebi.mkv", "en", 1, false),
            SubtitleDownloadQueue.Item("Movies/Dobi/Dobi.mkv", "de", null, false, sync = true, provider = "subdl", url = "https://example.org/x"),
        )
        every { downloads.lastDownloaded(any()) } returns listOf(
            "Movies/Arapef/Arapef.mkv" to SubtitleDownloadQueue.Downloaded("en", "Arapef.en.srt", 0, fit = 0.62),
            "Movies/Kolu/Kolu.mkv" to SubtitleDownloadQueue.Downloaded("en", "", 0, rejected = "doesn't fit"),
        )
        transcriptions.enqueue(listOf("Series-Shows/D/Dobi/Dobi S01E01.mkv", "Series-Shows/D/Dobi/Dobi S01E02.mkv"))
        transcriptions.claim("whisper/pc")

        val page = controller.subtitleQueuesPage()

        assertThat(page).contains(
            "2 queued, 7 downloaded", "Stopped.", "Continue", "Movies/Kebi/Kebi.mkv", "opensubtitles", "subdl, synced",
            "Arapef.en.srt (fit 62 %)", "not kept: doesn't fit",
            "<th>Queued</th><th>Worked on</th><th>Transcribed</th><th>Failed</th><th>Skipped</th>", "<td>whisper/pc</td>",
            "Series-Shows/D/Dobi/Dobi S01E01.mkv (since ",
            "Dobi S01E02.mkv",
            "name=\"from\" value=\"queues\"", "refresh",
        )
    }

    @Test
    fun `should come back to the queues from their buttons`() {
        assertThat(SubtitleCheckController.back(null, SubtitleCheckController.FROM_QUEUES)).isEqualTo("./subtitleQueues")
        assertThat(SubtitleCheckController.back("ger", null)).isEqualTo("./subtitles?language=de")
    }
}

package boat.web.admin

import boat.subtitles.InMemoryTranscriptionStore
import boat.subtitles.SubtitleDownloadQueue
import boat.subtitles.SubtitleDownloadService
import boat.subtitles.TranscriptionService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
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

    /** A library without any file counts as not mounted. */
    @BeforeEach
    fun mountLibrary() {
        File(library, "Movies/Opave/Opave.mkv").apply { parentFile.mkdirs(); writeText("x") }
    }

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
    fun `should queue the videos whose subtitles didn't fit for transcription`() {
        fun file(path: String) = File(library, path).apply { parentFile.mkdirs(); writeText("x") }
        listOf("Movies/K/Kebi.mkv", "Movies/K/Kolu.mkv", "Movies/K/Kolu.en.srt", "Movies/D/Dobi.mkv").forEach(::file)
        transcriptions.enqueue(listOf("Movies/D/Dobi.mkv"), listOf("en"))
        every { downloads.rejectedLanguages() } returns mapOf(
            "Movies/K/Kebi.mkv" to listOf("en", "de"), "Movies/K/Kolu.mkv" to listOf("en"),
            "Movies/G/Gone.mkv" to listOf("en"), "Movies/D/Dobi.mkv" to listOf("en"),
        )
        assertThat(controller.subtitleQueuesPage()).contains("Transcribe the 3 videos whose downloaded subtitle didn&#39;t fit".replace("&#39;", "'"))

        val location = java.net.URLDecoder.decode(controller.transcribeRejected().headers.location.toString(), "UTF-8")

        assertThat(location).contains("1 video(s) queued for transcription, 2 not")
        assertThat(transcriptions.status("Movies/K/Kebi.mkv")!!.languages).containsExactly("en", "de")
        assertThat(transcriptions.status("Movies/K/Kolu.mkv")).isNull()
        assertThat(transcriptions.status("Movies/G/Gone.mkv")).isNull()
    }

    @Test
    fun `should queue the videos skipped with an unsure language again`() {
        File(library, "Movies/K/Kebi.mkv").apply { parentFile.mkdirs(); writeText("x") }
        transcriptions.enqueue(listOf("Movies/K/Kebi.mkv", "Movies/G/Gone.mkv"))
        repeat(2) { transcriptions.skip(transcriptions.claim("anna/pc")!!.id, "anna/pc", null, "not sure which language it speaks (ko 40 %)") }
        assertThat(controller.subtitleQueuesPage()).contains("./transcribeUnsure", "Listen again to the 2 videos skipped with an unsure language")

        val location = java.net.URLDecoder.decode(controller.transcribeUnsure().headers.location.toString(), "UTF-8")

        assertThat(location).contains("1 video(s) queued for transcription, 1 not")
        assertThat(transcriptions.firstQueued(5).map { it.relativePath }).containsExactly("Movies/K/Kebi.mkv")
    }

    @Test
    fun `should come back to the queues from their buttons`() {
        assertThat(SubtitleCheckController.back(null, SubtitleCheckController.FROM_QUEUES)).isEqualTo("./subtitleQueues")
        assertThat(SubtitleCheckController.back("ger", null)).isEqualTo("./subtitles?language=de")
    }
}

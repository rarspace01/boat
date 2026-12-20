package boat.web.admin

import boat.core.BoatSettings
import boat.reencode.AnalysedFile
import boat.reencode.MediaStreams
import boat.reencode.ReencodeAnalysisService
import boat.reencode.SubtitleStream
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import java.io.File
import java.time.Instant

internal class SubtitleCheckControllerTest {

    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val controller = SubtitleCheckController(analysis, settings)

    private fun streams(vararg subtitles: SubtitleStream) =
        MediaStreams("h264", 1920, 1080, 8_000_000, emptyList(), 2700.0, subtitles = subtitles.toList())

    private fun analysed(files: List<AnalysedFile>, subtitleFiles: List<String> = emptyList()) =
        ReencodeAnalysisService.State.Analysed(Instant.now(), Instant.now(), files, includesMovies = false, stopped = false, fromCache = 0, subtitleFiles)

    @Test
    fun `should tell that the library is not set`() {
        libraryRoot = null

        assertThat(controller.subtitlesPage()).contains("RCLONEDIR is not set")
    }

    @Test
    fun `should not read a remote library`() {
        every { analysis.state } returns ReencodeAnalysisService.State.Idle

        assertThat(controller.subtitlesPage()).contains("needs RCLONEDIR to be a local folder", "disabled", "Nothing read yet.")
        controller.analyseSubtitles(true)

        verify(exactly = 0) { analysis.analyse(any(), any()) }
    }

    @Test
    fun `should start the analysis of a local library and keep the language`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.analyse(any(), any()) } returns true

        val response = controller.analyseSubtitles(true, language = "ger")

        verify { analysis.analyse(base, true) }
        assertThat(response.headers[HttpHeaders.LOCATION]).containsExactly("./subtitles?language=de")
    }

    @Test
    fun `should list the videos without subtitles by show`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(
            listOf(
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000, streams(SubtitleStream("subrip", "eng"))),
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000, streams()),
                AnalysedFile("Series-Shows/K/Kebi/Kebi.S01E01.mkv", 1000, streams()),
            ),
            subtitleFiles = listOf("Series-Shows/K/Kebi/Kebi.S01E01.de.srt"),
        )

        val any = controller.subtitlesPage()
        assertThat(any).contains("1 of 3 videos have no subtitles", "Dobi: 1 of 2 videos", "Dobi.S01E02.mkv", "English (en)", "German (de)")
        assertThat(any).doesNotContain("Kebi:")

        val english = controller.subtitlesPage(language = "en")
        assertThat(english).contains("2 of 3 videos have no subtitles in English", "Kebi: all 1 videos")
    }

    @Test
    fun `should show what was read so far while it runs, with a stop button`(@TempDir base: File) {
        libraryRoot = base.path
        val running = ReencodeAnalysisService.State.Running(Instant.now(), includesMovies = false)
        running.files += AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000, streams())
        every { analysis.state } returns running

        val page = controller.subtitlesPage()

        assertThat(page).contains("read 1 of 0 videos found so far, still listing", "refresh", "stopSubtitleCheck", "Dobi: all 1 videos")
        controller.stopSubtitleCheck()
        verify { analysis.stop() }
    }
}

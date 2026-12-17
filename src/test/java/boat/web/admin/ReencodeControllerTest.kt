package boat.web.admin

import boat.core.BoatSettings
import boat.reencode.AnalysedFile
import boat.reencode.AudioStream
import boat.reencode.AudioTarget
import boat.reencode.MediaStreams
import boat.reencode.ReencodeAnalysisService
import boat.reencode.ReencodeOptions
import boat.reencode.TargetCodec
import boat.reencode.TargetQuality
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import java.io.File
import java.time.Instant

internal class ReencodeControllerTest {

    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val controller = ReencodeController(analysis, settings)

    private val episode = MediaStreams("h264", 1920, 1080, 8_000_000, listOf(AudioStream("ac3", 6, 448_000, "eng")), 2700.0)
    private val episodeSize = (8_448_000L * 2700 / 8)

    @Test
    fun `should tell that the library is not set`() {
        libraryRoot = null
        every { analysis.state } returns ReencodeAnalysisService.State.Idle

        assertThat(controller.reencodePage()).contains("RCLONEDIR is not set")
    }

    @Test
    fun `should not read a remote library`() {
        every { analysis.state } returns ReencodeAnalysisService.State.Idle

        assertThat(controller.reencodePage()).contains("needs RCLONEDIR to be a local folder", "disabled", "Nothing read yet.")
        controller.analyseReencode(true)

        verify(exactly = 0) { analysis.analyse(any(), any()) }
    }

    @Test
    fun `should start the analysis of a local library and keep the options of the estimate`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.analyse(any(), any()) } returns true

        val response = controller.analyseReencode(true, codec = "HEVC", maxHeight = 720, machine = "CPU_16")

        verify { analysis.analyse(base, true) }
        assertThat(response.headers[HttpHeaders.LOCATION]).containsExactly(
            "./reencode?codec=HEVC&quality=BALANCED&maxHeight=720&audio=OPUS&minSaving=25&machine=CPU_16"
        )
    }

    @Test
    fun `should show the estimate of what was read so far while it runs, with a stop button`(@TempDir base: File) {
        libraryRoot = base.path
        val running = ReencodeAnalysisService.State.Running(Instant.now(), includesMovies = false)
        running.files += AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", episodeSize, episode)
        every { analysis.state } returns running

        val page = controller.reencodePage()

        assertThat(page).contains("read 1 of 0 videos found so far, still listing", "refresh", "stopReencodeAnalysis", "Dobi", "h264 1080p 8.0 Mbit/s", "ac3 5.1 eng")
    }

    @Test
    fun `should tell how long re-encoding takes on the machine chosen`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns ReencodeAnalysisService.State.Analysed(
            Instant.now(), Instant.now(),
            List(40) { AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E$it.mkv", episodeSize, episode) },
            includesMovies = false, stopped = false, fromCache = 0,
        )

        // 40 episodes of 45 min at 25 frames/s, SVT-AV1 at 30 frames/s: 25 h on 8 cores, half as fast on 4 (50 h)
        assertThat(controller.reencodePage()).contains("Re-encoding the 40 videos takes about 25 h of encoding on an 8-core CPU", "<td class=\"number\">25 h</td>")
        assertThat(controller.reencodePage(machine = "CPU_4")).contains("about 2 days of encoding on a 4-core CPU", "<option value=\"CPU_4\" selected")
    }

    @Test
    fun `should round the encoding time to what the estimate can tell`() {
        assertThat(ReencodeController.encodeTime(0.0)).isEqualTo("-")
        assertThat(ReencodeController.encodeTime(20.0)).isEqualTo("1 min")
        assertThat(ReencodeController.encodeTime(2250.0)).isEqualTo("37 min")
        assertThat(ReencodeController.encodeTime(25 * 3600.0)).isEqualTo("25 h")
        assertThat(ReencodeController.encodeTime(30 * 24 * 3600.0)).isEqualTo("30 days")
    }

    @Test
    fun `should tell how fast it reads and how long the rest takes`() {
        val since = Instant.parse("2026-12-16T10:00:00Z")
        val running = ReencodeAnalysisService.State.Running(since, includesMovies = false)
        repeat(600) { running.files += AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E$it.mkv", episodeSize, episode) }
        running.fromCacheCount.set(100)
        val now = since.plusSeconds(100)

        // still listing: no end known yet
        assertThat(ReencodeController.progress(running, 600, now)).startsWith("read 600 of 0 videos found so far, still listing (100 from the cache, 5.0 files/s)")

        running.total = 50_600
        assertThat(ReencodeController.progress(running, 600, now)).startsWith("read 600 of 50600 videos (100 from the cache, 5.0 files/s, about 2 h 46 min to go)")
    }

    @Test
    fun `should list only the shows which save most while it runs`(@TempDir base: File) {
        libraryRoot = base.path
        val running = ReencodeAnalysisService.State.Running(Instant.now(), includesMovies = false)
        repeat(ReencodeController.RUNNING_ROWS + 5) { running.files += AnalysedFile("Series-Shows/D/Dobi $it/Dobi.S01E01.mkv", episodeSize, episode) }
        every { analysis.state } returns running

        assertThat(controller.reencodePage()).contains("… and 5 more, all are listed when it is done.")
    }

    @Test
    fun `should show the estimate per show and the files which could not be read`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns ReencodeAnalysisService.State.Analysed(
            Instant.now(), Instant.now(),
            listOf(
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", episodeSize, episode),
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E02.mkv", episodeSize, null, "Invalid data"),
                AnalysedFile("Series-Shows/A/Arapef/Arapef.S01E01.mkv", 1000, episode.copy(videoCodec = "av1", videoBitrate = 1_000)),
            ),
            includesMovies = false, stopped = true, fromCache = 2,
        )

        val page = controller.reencodePage(codec = "HEVC")

        assertThat(page).contains(
            "3 videos read", "2 from the cache", "Stopped before the end", "Series-Shows: saves about",
            "1/2 (1 unread)", "0/1", "ffprobe could not read 1 videos", "Series-Shows/D/Dobi/Dobi.S01E02.mkv (Invalid data)",
            "<option value=\"HEVC\" selected",
        )
        assertThat(page).doesNotContain("stopReencodeAnalysis")
        // the show which saves most comes first
        assertThat(page.indexOf("Dobi")).isLessThan(page.indexOf("Arapef"))
    }

    @Test
    fun `should take only known options and fall back to the defaults`() {
        assertThat(ReencodeController.options("HEVC", "HIGH", 720, "KEEP", 40))
            .isEqualTo(ReencodeOptions(TargetCodec.HEVC, TargetQuality.HIGH, 720, AudioTarget.KEEP, 40))
        assertThat(ReencodeController.options("x", "<b>", 333, null, 99)).isEqualTo(ReencodeOptions())
        assertThat(ReencodeController.options(null, null, 0, null, null).maxHeight).isNull()
    }

    @Test
    fun `should stop the analysis`() {
        controller.stopReencodeAnalysis()

        verify { analysis.stop() }
    }
}

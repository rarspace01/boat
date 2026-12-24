package boat.web.admin

import boat.core.BoatSettings
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.reencode.AnalysedFile
import boat.reencode.MediaStreams
import boat.reencode.ReencodeAnalysisService
import boat.transfer.QualityUpgrade
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import java.io.File
import java.time.Instant

internal class LowQualityControllerTest {

    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val controller = LowQualityController(analysis, queueService, transferService, settings)

    private val season = MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 1, minimumHeight = 1080)
    private val episode = season.copy(season = 2, episode = 1)
    private val movie = MediaItem("Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-5}", minimumHeight = 1080)

    private fun video(path: String, height: Int) = AnalysedFile(path, 1_000, MediaStreams("h264", height * 16 / 9, height, null, emptyList(), 2700.0))

    private val files = listOf(
        video("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", 720),
        video("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E02.mkv", 480),
        video("Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E01.mkv", 720),
        video("Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E02.mkv", 1080),
        video("Movies/A/Arapef (2009) {tmdb-5}.mkv", 720),
        video("Movies/B/Bogabo (2015) {tmdb-6}.mkv", 1080),
    )

    private fun analysed() {
        every { analysis.state } returns ReencodeAnalysisService.State.Analysed(
            Instant.now(), Instant.now(), files, includesMovies = true, stopped = false, fromCache = 0,
        )
    }

    private fun checkbox(page: String, key: String): String = Regex("<input[^>]*value=\"$key\"[^>]*>").find(page)!!.value

    @Test
    fun `should tell that the library is not set or not local`() {
        every { analysis.state } returns ReencodeAnalysisService.State.Idle
        assertThat(controller.lowQualityPage()).contains("needs RCLONEDIR to be a local folder", "Nothing read yet.")
        controller.analyseLowQuality("ALL")
        verify(exactly = 0) { analysis.analyse(any(), any(), any()) }

        libraryRoot = null
        assertThat(controller.lowQualityPage()).contains("RCLONEDIR is not set")
    }

    @Test
    fun `should start and stop the analysis`(@TempDir base: File) {
        libraryRoot = base.path

        listOf("MOVIES", "SERIES", null).forEach { controller.analyseLowQuality(it) }
        controller.stopLowQuality()

        verify { analysis.analyse(base, includeMovies = true, includeSeries = false) }
        verify { analysis.analyse(base, includeMovies = false, includeSeries = true) }
        verify { analysis.analyse(base, includeMovies = true, includeSeries = true) }
        verify { analysis.stop() }
    }

    @Test
    fun `should list everything of low quality, a season as one, and select only the movies at first`() {
        analysed()

        val page = controller.lowQualityPage()

        assertThat(page).contains("1 movies and 3 episodes are only there below 1080p", "Season 1, all 2 episodes in the library: 480p-720p", "S02E01: 720p", "Arapef (2009)")
        assertThat(page).doesNotContain("Bogabo")
        val series = listOf("series-tvdb-1-S1", "series-tvdb-1-S2E1")
        fun selected(select: String?) = controller.lowQualityPage(select = select).let { shown ->
            (series + "movie-tmdb-5").filter { "checked" in checkbox(shown, it) }
        }
        assertThat(selected(null)).containsExactly("movie-tmdb-5")
        assertThat(selected("series")).isEqualTo(series)
        assertThat(selected("all")).isEqualTo(series + "movie-tmdb-5")
        assertThat(selected("none")).isEmpty()
        (series + "movie-tmdb-5").forEach { assertThat(checkbox(page, it)).doesNotContain("disabled") }
    }

    @Test
    fun `should show what was found so far while it runs, without a form to queue it`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns ReencodeAnalysisService.State.Running(Instant.now(), includesMovies = true).also { it.files += files }

        assertThat(controller.lowQualityPage()).contains("refresh", "stopLowQuality", "S02E01: 720p").doesNotContain("queueLowQuality")
        controller.queueLowQuality(listOf("movie-tmdb-5"))
        verify(exactly = 0) { queueService.addAll(any()) }
    }

    @Test
    fun `should queue the selected ones in better quality`() {
        analysed()

        val response = controller.queueLowQuality(listOf("series-tvdb-1-S1", "series-tvdb-1-S2E1", "movie-tmdb-5", "movie-tmdb-6", "x"))

        verify(exactly = 1) { queueService.addAll(match { it.toSet() == setOf(season, episode, movie) && it.size == 3 }) }
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("1+movie%28s%29%2C+1+season%28s%29+and+1+episode%28s%29")
    }

    @Test
    fun `should list and queue only what is below the chosen resolution`() {
        analysed()

        val page = controller.lowQualityPage(select = "all", below = 720)
        assertThat(page).contains("0 movies and 1 episodes are only there below 720p", "S01E02: 480p", "<b>below 720p</b>")
            .contains("select=all&amp;below=480", "select=none&amp;below=720").doesNotContain("Arapef", "S02E01")
        assertThat(checkbox(page, "series-tvdb-1-S1E2")).contains("checked")
        assertThat(checkbox(page, "720")).contains("name=\"below\"")
        // the limit can be changed again if nothing is below it
        assertThat(controller.lowQualityPage(below = 360)).contains("below=1080").doesNotContain("queueLowQuality")
        assertThat(controller.lowQualityPage(below = 5)).contains("Arapef")

        val response = controller.queueLowQuality(listOf("series-tvdb-1-S1E2", "movie-tmdb-5"), below = 720)
        verify(exactly = 1) { queueService.addAll(listOf(season.copy(episode = 2))) }
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("below=720")
    }

    @Test
    fun `should queue in 720p only what is below it`() {
        analysed()

        assertThat(controller.lowQualityPage()).contains("<b>1080p or better</b>", "below=720&amp;target=720")
        val page = controller.lowQualityPage(select = "all", target = 720)
        assertThat(page).contains("<b>720p, better only without it</b>", "<b>below 720p</b>", "S01E02: 480p", "below=480&amp;target=720")
            .doesNotContain("Arapef", "S02E01", "below 1080p")
        assertThat(Regex("<input[^>]*name=\"target\"[^>]*>").find(page)!!.value).contains("value=\"720\"")

        val response = controller.queueLowQuality(listOf("series-tvdb-1-S1E2", "movie-tmdb-5"), below = 1080, target = 720)
        verify(exactly = 1) { queueService.addAll(listOf(season.copy(episode = 2, minimumHeight = 720))) }
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("below=720&target=720")
        // another quality isn't offered
        assertThat(controller.lowQualityPage(target = 5)).contains("<b>1080p or better</b>")
    }

    @Test
    fun `should not queue again what is queued or downloading`() {
        analysed()
        // no pack of the season was found, its episodes are queued one by one
        every { queueService.getQueue() } returns listOf(season.copy(episode = 2), movie.copy(minimumHeight = null))
        every { transferService.getAll() } returns listOf(
            Transfer(remoteMediaId = "{tvdb-1}", mediaType = MediaType.Series, season = 2, transferStatus = TransferStatus.ADDED, upgrade = QualityUpgrade(1080, listOf(1))),
            Transfer(remoteMediaId = "{tmdb-5}", mediaType = MediaType.Movie, transferStatus = TransferStatus.ERROR, upgrade = QualityUpgrade(1080)),
        )

        val page = controller.lowQualityPage()
        assertThat(checkbox(page, "series-tvdb-1-S1")).contains("disabled").doesNotContain("checked")
        assertThat(page).contains("480p-720p (queued already)", "S02E01: 720p (downloading already)")

        // the transfer of the movie failed, it can be queued again
        controller.queueLowQuality(listOf("series-tvdb-1-S1", "series-tvdb-1-S2E1", "movie-tmdb-5"))
        verify(exactly = 1) { queueService.addAll(listOf(movie)) }
    }
}

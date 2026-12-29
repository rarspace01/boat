package boat.web.admin

import boat.core.BoatSettings
import boat.jobs.DownloadMonitor
import boat.rename.QualityLevel
import boat.savings.SavingsOptions
import boat.savings.SavingsRecord
import boat.savings.SmallerVersionsService
import boat.savings.Suggestion
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SmallerVersionsControllerTest {
    @TempDir
    lateinit var library: File

    private val service: SmallerVersionsService = mockk(relaxed = true)
    private val jobs: DownloadMonitor = mockk(relaxed = true)
    private var root: String? = null
    private val controller = SmallerVersionsController(service, jobs, BoatSettings { key -> root.takeIf { key == BoatSettings.RCLONE_DIR } })

    private fun suggestion(number: Int, warning: String? = null) =
        Suggestion("Arapef.2009.$number", "magnet:?xt=urn:btih:%040x".format(number), 5_000_000_000, 25_000_000_000L - number, 1080, 40, warning = warning)

    private fun idle() {
        root = library.path
        every { service.state } returns SmallerVersionsService.State.Idle
        every { service.lastOptions } returns SavingsOptions()
        every { service.found() } returns emptyList()
    }

    @Test
    fun `should offer the quality levels, balanced first chosen`() {
        idle()
        val page = controller.smallerVersions()

        QualityLevel.entries.forEach { assertThat(page).contains(it.label) }
        assertThat(Regex("<option[^>]*BALANCED[^>]*>").find(page)!!.value).contains("selected")
        assertThat(page).contains("Search the next batch").doesNotContain("RCLONEDIR")
    }

    @Test
    fun `should need a local library`() {
        idle()
        root = "remote:Library"

        assertThat(controller.smallerVersions()).contains("needs RCLONEDIR to be a local folder")
        controller.searchSmallerVersions()
        verify(exactly = 0) { service.start(any(), any()) }
    }

    @Test
    fun `should start with the chosen values and the defaults for others`() {
        idle()
        controller.searchSmallerVersions("SERIES", 2160, 1080, "HIGH", 50, 25)
        controller.searchSmallerVersions("x", 1, 2, "y", 3, 999_999)

        verify { service.start(any(), SavingsOptions(movies = false, series = true, 2160, 1080, QualityLevel.HIGH, 50, 25)) }
        verify { service.start(any(), SavingsOptions()) }
    }

    @Test
    fun `should show what was found while it runs`() {
        idle()
        every { service.state } returns SmallerVersionsService.State.Running(Instant.now(), SavingsOptions())
        every { service.found() } returns listOf(
            SavingsRecord(
                "movie-tmdb-5", "{tmdb-5}", "Arapef", 2009, null, "Movies/A", 30_000_000_000, "30.0 GB, 1080p, h264", "k", 1080,
                (1..5).map { suggestion(it, "another <year>".takeIf { _ -> it == 5 }) }, requested = listOf(suggestion(1).key),
            )
        )

        val page = controller.smallerVersions()

        assertThat(page).contains("0 of 100 searches", "http-equiv=\"refresh\"", "Arapef (2009)", "30.0 GB, 1080p, h264", "-25.0 GB", "about 40 % of the quality", "2 more")
        assertThat(page).contains("Added, download again", "another &lt;year&gt;", "level=BALANCED")
        assertThat(page).doesNotContain("Search the next batch")
    }

    @Test
    fun `should download a suggestion`() {
        every { service.download("movie-tmdb-5", "abc") } returns "Added it"

        assertThat(controller.downloadSmallerVersion("movie-tmdb-5", "abc").headers.location.toString()).contains("message=Added")
        verify { jobs.requestSync() }
    }
}

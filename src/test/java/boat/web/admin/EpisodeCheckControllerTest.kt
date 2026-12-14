package boat.web.admin

import boat.core.BoatSettings
import boat.media.MediaItem
import boat.queue.QueueService
import boat.rename.EpisodeCheckService
import boat.rename.EpisodeCompleteness
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import java.io.File
import java.nio.file.Path
import java.time.Instant

internal class EpisodeCheckControllerTest {

    private val episodeCheck: EpisodeCheckService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val queueService: QueueService = mockk(relaxed = true)
    private val controller = EpisodeCheckController(episodeCheck, queueService, settings)

    @Test
    fun `should tell that the library is not set`() {
        libraryRoot = null
        every { episodeCheck.state } returns EpisodeCheckService.State.Idle

        assertThat(controller.episodeCheckPage()).contains("RCLONEDIR is not set")
    }

    @Test
    fun `should not check a remote library`() {
        every { episodeCheck.state } returns EpisodeCheckService.State.Idle

        assertThat(controller.episodeCheckPage()).contains("needs RCLONEDIR to be a local folder", "disabled")
        controller.checkEpisodes(null)

        verify(exactly = 0) { episodeCheck.check(any()) }
    }

    @Test
    fun `should start the check of a local library`(@TempDir base: Path) {
        libraryRoot = base.toString()

        controller.checkEpisodes(null)

        verify { episodeCheck.check(base.toFile()) }
    }

    @Test
    fun `should show the progress of a running check`(@TempDir base: Path) {
        libraryRoot = base.toString()
        every { episodeCheck.state } returns EpisodeCheckService.State.Running(Instant.now(), 12)

        assertThat(controller.episodeCheckPage()).contains("checked 0 of 12 shows", "refresh")
    }

    private fun checked(library: File): EpisodeCheckService.State.Checked {
        fun folder(name: String) = File(library, "Series-Shows/D/$name")
        return EpisodeCheckService.State.Checked(
            library,
            listOf(
                EpisodeCompleteness.ShowCheck(
                    folder("Dobi {tvdb-1}"), "tvdb-1", aired = 7, present = 2,
                    missing = mapOf(1 to listOf(2, 3), 2 to listOf(1, 2, 3)), airedBySeason = mapOf(1 to 4, 2 to 3),
                ),
                EpisodeCompleteness.ShowCheck(folder("Dibo {tvdb-2}"), "tvdb-2", aired = 3, present = 3, airedBySeason = mapOf(1 to 3)),
                EpisodeCompleteness.ShowCheck(folder("Arapef"), null, note = "no id in the folder name, rename it first"),
                EpisodeCompleteness.ShowCheck(
                    folder("Dabo {tmdb-3}"), "tmdb-3", aired = 2, present = 1, missing = mapOf(1 to listOf(2)), airedBySeason = mapOf(1 to 2),
                ),
            ),
            Instant.now(),
            id = "check-1",
        )
    }

    @Test
    fun `should list the missing episodes of each show`(@TempDir base: Path) {
        libraryRoot = base.toString()
        every { episodeCheck.state } returns checked(base.toFile())

        val page = controller.episodeCheckPage()

        assertThat(page).contains(
            "4 shows checked", "1 complete", "2 with 6 missing episodes", "1 not checked",
            "Series-Shows/D/Dobi {tvdb-1}", "2 of 7 aired episodes, 5 missing",
            "Season 1: missing E02-E03", "Season 2: all 3 episodes missing",
            "Series-Shows/D/Arapef", "no id in the folder name", "Series-Shows/D/Dibo {tvdb-2} (3 episodes)",
            "queueMissingEpisodes", "check-1", "Queue the missing episodes of all 2 shows",
        )
    }

    @Test
    fun `should queue the missing episodes of the selected shows`(@TempDir base: Path) {
        every { episodeCheck.state } returns checked(base.toFile())
        val queued = slot<List<MediaItem>>()
        every { queueService.addAll(capture(queued)) } returns Unit

        val response = controller.queueMissingEpisodes("check-1", listOf(3), null, null)

        assertThat(queued.captured.map { Triple(it.id, it.season, it.episode) }).containsExactly(Triple("{tmdb-3}", 1, 2))
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("queued+1+missing")
    }

    @Test
    fun `should queue the missing episodes of all shows`(@TempDir base: Path) {
        every { episodeCheck.state } returns checked(base.toFile())
        val queued = slot<List<MediaItem>>()
        every { queueService.addAll(capture(queued)) } returns Unit

        controller.queueMissingEpisodes("check-1", null, true, null)

        // season 2 of Dobi is the last one, it may still be airing, so its episodes are queued one by one
        assertThat(queued.captured.map { Triple(it.title, it.season, it.episode) }).containsExactly(
            Triple("Dobi", 1, 2), Triple("Dobi", 1, 3), Triple("Dobi", 2, 1), Triple("Dobi", 2, 2), Triple("Dobi", 2, 3), Triple("Dabo", 1, 2),
        )
    }

    @Test
    fun `should queue nothing without a selection or for another check`(@TempDir base: Path) {
        every { episodeCheck.state } returns checked(base.toFile())

        controller.queueMissingEpisodes("check-1", null, null, null)
        val response = controller.queueMissingEpisodes("check-0", listOf(0), null, null)

        verify { queueService.addAll(emptyList()) }
        verify(exactly = 1) { queueService.addAll(any()) }
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("nothing+was+queued")
    }
}

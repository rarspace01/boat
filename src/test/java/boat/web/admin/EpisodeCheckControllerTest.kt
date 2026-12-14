package boat.web.admin

import boat.core.BoatSettings
import boat.rename.EpisodeCheckService
import boat.rename.EpisodeCompleteness
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.time.Instant

internal class EpisodeCheckControllerTest {

    private val episodeCheck: EpisodeCheckService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val controller = EpisodeCheckController(episodeCheck, settings)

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

    @Test
    fun `should list the missing episodes of each show`(@TempDir base: Path) {
        libraryRoot = base.toString()
        val library = base.toFile()
        fun folder(name: String) = File(library, "Series-Shows/D/$name")
        every { episodeCheck.state } returns EpisodeCheckService.State.Checked(
            library,
            listOf(
                EpisodeCompleteness.ShowCheck(
                    folder("Dobi {tvdb-1}"), "tvdb-1", aired = 7, present = 2,
                    missing = mapOf(1 to listOf(2, 3), 2 to listOf(1, 2, 3)), airedBySeason = mapOf(1 to 4, 2 to 3),
                ),
                EpisodeCompleteness.ShowCheck(folder("Dibo {tvdb-2}"), "tvdb-2", aired = 3, present = 3, airedBySeason = mapOf(1 to 3)),
                EpisodeCompleteness.ShowCheck(folder("Arapef"), null, note = "no id in the folder name, rename it first"),
            ),
            Instant.now(),
        )

        val page = controller.episodeCheckPage()

        assertThat(page).contains(
            "3 shows checked", "1 complete", "1 with 5 missing episodes", "1 not checked",
            "Series-Shows/D/Dobi {tvdb-1}", "2 of 7 aired episodes, 5 missing",
            "Season 1: missing E02-E03", "Season 2: all 3 episodes missing",
            "Series-Shows/D/Arapef", "no id in the folder name", "Series-Shows/D/Dibo {tvdb-2} (3 episodes)",
        )
    }
}

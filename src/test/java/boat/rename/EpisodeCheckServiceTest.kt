package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.Executor

internal class EpisodeCheckServiceTest {

    private val completeness = EpisodeCompleteness({ id, _ -> if (id == "tvdb-1") setOf(1 to 1, 1 to 2) else null }) { LocalDate.of(2026, 12, 14) }

    // runs the check right away instead of on a thread of its own
    private val service = EpisodeCheckService(completeness, Executor { it.run() })

    private fun file(base: Path, path: String) = File(base.toFile(), path).apply { parentFile.mkdirs(); writeText("x") }

    @Test
    fun `should check every show folder below the letter folders`(@TempDir base: Path) {
        file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        file(base, "Series-Shows/A/Arapef/Arapef.S01E01.mkv")
        file(base, "Movies/A/Arapef (2009) {tmdb-5}.mkv")

        assertThat(service.check(base.toFile())).isTrue()

        val state = service.state as EpisodeCheckService.State.Checked
        assertThat(state.shows.map { it.folder.name }).containsExactly("Arapef", "Dobi {tvdb-1}")
        assertThat(state.shows[0].isChecked).isFalse()
        assertThat(state.shows[1].missing).isEqualTo(mapOf(1 to listOf(2)))
    }

    @Test
    fun `should fail without a series folder`(@TempDir base: Path) {
        service.check(base.toFile())

        assertThat((service.state as EpisodeCheckService.State.Failed).message).contains("no Series-Shows folder")
    }
}

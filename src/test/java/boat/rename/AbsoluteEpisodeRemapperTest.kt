package boat.rename

import boat.info.TheTVDBService.EpisodeNumbers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

internal class AbsoluteEpisodeRemapperTest {

    /** Season 1 has 3 episodes, season 2 has 4 (absolute 4 to 7). */
    private val episodes = (1..3).map { EpisodeNumbers(1, it, it) } + (1..4).map { EpisodeNumbers(2, it, 3 + it) }

    private fun show(base: Path, vararg files: String): File = File(base.toFile(), "D/Dobi {tvdb-1}").also { folder ->
        files.forEach { File(folder, it).apply { parentFile.mkdirs(); writeText("x") } }
    }

    private fun plan(show: File, table: List<EpisodeNumbers> = episodes) =
        AbsoluteEpisodeRemapper { table }.plan(show, "1").associate { it.file.name to (it.target?.relativeTo(show)?.path to it.note) }

    @Test
    fun `should move an absolute number to the season and episode of TVDB`(@TempDir base: Path) {
        val show = show(base, "Season 1/Dobi.S01E01.mkv", "Season 1/Dobi.S01E06.1080p.mkv", "Season 1/Dobi.S01E06.1080p.ass")

        assertThat(plan(show)).isEqualTo(
            mapOf(
                "Dobi.S01E06.1080p.mkv" to ("Season 2/Dobi.S02E03.1080p.mkv" to ""),
                "Dobi.S01E06.1080p.ass" to ("Season 2/Dobi.S02E03.1080p.ass" to ""),
            )
        )
    }

    @Test
    fun `should leave the episodes of season 1 and files of other seasons alone`(@TempDir base: Path) {
        val show = show(base, "Season 1/Dobi.S01E03.mkv", "Season 2/Dobi.S02E04.mkv")

        assertThat(plan(show)).isEmpty()
    }

    @Test
    fun `should not guess a number TVDB has no episode for`(@TempDir base: Path) {
        val show = show(base, "Season 1/Dobi.S01E09.mkv")

        assertThat(plan(show)["Dobi.S01E09.mkv"]).isEqualTo(null to "S01E09 is beyond season 1 (3 episodes) and no episode has the absolute number 9")
    }

    @Test
    fun `should not move if the absolute number is not unique`(@TempDir base: Path) {
        val show = show(base, "Season 1/Dobi.S01E05.mkv")
        val twice = episodes + EpisodeNumbers(3, 1, 5)

        assertThat(plan(show, twice)["Dobi.S01E05.mkv"]).isEqualTo(null to "5 is the absolute number of 2 episodes")
    }

    @Test
    fun `should say if TVDB has no episodes and not collide with an existing file`(@TempDir base: Path) {
        val show = show(base, "Season 1/Dobi.S01E06.mkv", "Season 2/Dobi.S02E03.mkv")

        assertThat(plan(show)["Dobi.S01E06.mkv"]).isEqualTo(null to "would collide with Dobi.S02E03.mkv")
        assertThat(plan(show, emptyList())["Dobi.S01E06.mkv"]).isEqualTo(null to "TVDB has no episodes for {tvdb-1}")
    }
}

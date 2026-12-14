package boat.rename

import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.time.LocalDate

internal class EpisodeCompletenessTest {

    private val today = LocalDate.of(2026, 12, 14)

    /** Season 1 has 4 episodes, season 2 has 3. */
    private val aired = (1..4).map { 1 to it }.toSet() + (1..3).map { 2 to it }

    private fun show(base: Path, name: String, vararg files: String): File = File(base.toFile(), "Series-Shows/D/$name").also { folder ->
        folder.mkdirs()
        files.forEach { File(folder, it).apply { parentFile.mkdirs(); writeText("x") } }
    }

    private fun completeness(episodes: Set<Pair<Int, Int>>? = aired) = EpisodeCompleteness({ _, _ -> episodes }) { today }

    @Test
    fun `should find a show with all aired episodes complete`(@TempDir base: Path) {
        val show = show(
            base, "Dobi {tvdb-1}", "Season 1/Dobi.S01E01-E02.1080p.mkv", "Season 1/Dobi.S01E03.mkv", "Season 1/Dobi.S01E04.mp4",
            "Season 2/Dobi.S02E01.mkv", "Season 2/Dobi.S02E02.mkv", "Season 2/Dobi.S02E03.mkv",
        )

        val check = completeness().check(show)

        assertThat(check.isComplete).isTrue()
        assertThat(check.aired).isEqualTo(7)
        assertThat(check.present).isEqualTo(7)
    }

    @Test
    fun `should list the missing episodes by season`(@TempDir base: Path) {
        val show = show(base, "Dobi {tvdb-1}", "Season 1/Dobi.S01E01.mkv", "Season 1/Dobi.S01E04.mkv", "Season 3/Dobi.S03E01.mkv")

        val check = completeness().check(show)

        assertThat(check.isComplete).isFalse()
        assertThat(check.missing).isEqualTo(mapOf(1 to listOf(2, 3), 2 to listOf(1, 2, 3)))
        assertThat(check.missesWholeSeason(1)).isFalse()
        assertThat(check.missesWholeSeason(2)).isTrue()
        assertThat(check.extra).isEqualTo(mapOf(3 to listOf(1)))
        assertThat(check.missingCount).isEqualTo(5)
    }

    @Test
    fun `should not count subtitles, specials or extras as episodes`(@TempDir base: Path) {
        val show = show(
            base, "Dobi {tvdb-1}", "Season 1/Dobi.S01E01.srt", "Specials/Dobi.S00E01.mkv", "Featurettes/Dobi.S01E02.mkv",
            "Season 1/Dobi.S01E03.nfo",
        )

        assertThat(EpisodeCompleteness.episodesOnDisk(show)).isEmpty()
    }

    @Test
    fun `should not check a show without an id or unknown to the database`(@TempDir base: Path) {
        assertThat(completeness().check(show(base, "Dobi", "Dobi.S01E01.mkv")).note).contains("no id")
        assertThat(completeness(null).check(show(base, "Dobi {tmdb-2}", "Dobi.S01E01.mkv")).note).contains("{tmdb-2}")
        assertThat(EpisodeCompleteness({ _, _ -> error("offline") }).check(show(base, "Dobi {tvdb-3}")).isChecked).isFalse()
    }

    @Test
    fun `should queue every missing episode on its own, also of a season missing as a whole`(@TempDir base: Path) {
        val show = show(base, "Dobi {tvdb-1}", "Season 1/Dobi.S01E01.mkv")
        val threeSeasons = aired + (1..2).map { 3 to it }

        val items = completeness(threeSeasons).check(show).missingMediaItems()

        assertThat(items.map { Triple(it.title, it.season, it.episode) }).containsExactly(
            Triple("Dobi", 1, 2), Triple("Dobi", 1, 3), Triple("Dobi", 1, 4),
            Triple("Dobi", 2, 1), Triple("Dobi", 2, 2), Triple("Dobi", 2, 3), Triple("Dobi", 3, 1), Triple("Dobi", 3, 2),
        )
        assertThat(items).allMatch { it.id == "{tvdb-1}" && it.type == MediaType.Series }
    }

    @Test
    fun `should queue nothing for a show which wasn't checked`(@TempDir base: Path) {
        assertThat(completeness().check(show(base, "Dobi", "Dobi.S01E01.mkv")).missingMediaItems()).isEmpty()
    }

    @Test
    fun `should write the missing episodes as ranges`() {
        assertThat(EpisodeCompleteness.episodeRanges(listOf(7, 1, 2, 3, 10, 11))).isEqualTo("E01-E03, E07, E10-E11")
        assertThat(EpisodeCompleteness.episodeRanges(listOf(4))).isEqualTo("E04")
    }
}

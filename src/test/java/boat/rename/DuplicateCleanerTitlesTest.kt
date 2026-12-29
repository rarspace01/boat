package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Titles of episodes which are the same or not, in the orders and forms the other tests don't have. */
internal class DuplicateCleanerTitlesTest {

    private fun differ(folder: String?, names: List<String>, vararg titles: String): Boolean {
        val base = if (folder == null) "Downloads" else "Series-Shows/K/$folder/Season 1"
        return DuplicateCleaner.differentTitlesOf(titles.map { File("$base/$it.S01E01.mkv") }, names).size > 1
    }

    @Test
    fun shouldTakeTheOfficialNamesWithoutAShowFolder() {
        assertThat(differ(null, listOf("Kolu Pabi", "Kolu Pabi Wobe"), "Kolu Pabi", "Kolu Pabi Wobe")).isFalse()
        // the first name is the show, a sequel of it is another work
        assertThat(differ(null, listOf("Kolu Pabi", "Kolu Pabi 2"), "Kolu Pabi", "Kolu Pabi 2")).isTrue()
        assertThat(differ(null, emptyList(), "Kolu Pabi", "Wobe Lada")).isTrue()
    }

    @Test
    fun shouldIgnoreFilesWithoutATitle() {
        assertThat(differ("Kolu Pabi {tvdb-1}", emptyList(), "", "Kolu Pabi")).isFalse()
        assertThat(DuplicateCleaner.episodeTitleOf(File(" - .S01E01.mkv"))).isNull()
        assertThat(DuplicateCleaner.episodeTitleOf(File("Kolu Pabi.mkv"))).isNull()
    }

    @Test
    fun shouldTakeTheTitlesInEitherOrder() {
        // cut at a dash
        assertThat(differ("Bogabo Nuk-0 {tvdb-2}", emptyList(), "Bogabo Nuk", "Bogabo Nuk-0")).isFalse()
        // the show with its last words left out
        assertThat(differ("Bogabo Nuk Dobi {tvdb-2}", emptyList(), "Bogabo Nuk Dobi", "Bogabo Nuk")).isFalse()
        assertThat(differ("Bogabo Nuk Dobi {tvdb-2}", emptyList(), "Bogabo Nuk", "Bogabo Nuk Dobi")).isFalse()
        // but not a sequel or a season left out
        assertThat(differ("Bogabo Nuk Final {tvdb-2}", emptyList(), "Bogabo Nuk", "Bogabo Nuk Final")).isTrue()
        // words in front of the show
        assertThat(differ("Dobi {tvdb-2}", emptyList(), "Dobi", "Nuk Cikes Dobi")).isFalse()
        // a possessive left out of either
        assertThat(differ("Cike Tag {tvdb-2}", emptyList(), "Nuk Apuziperot Gofe", "Bogabos Nuk Apuziperot Gofe")).isFalse()
        // an abbreviation on either side
        assertThat(differ("Bogabo Deep Space Nine {tvdb-3}", emptyList(), "Bogabo Deep Space Nine", "Bogabo DS9")).isFalse()
    }

    @Test
    fun shouldTakeAHighNumberLeftOutOfTheShowAsTheSame() {
        assertThat(differ("Bogabo 5 {tvdb-2}", emptyList(), "Bogabo", "Bogabo 5")).isFalse()
        assertThat(differ("Bogabo 5 (1994) {tvdb-2}", emptyList(), "Bogabo 5", "Bogabo")).isFalse()
        assertThat(differ("Bogabo 13 {tvdb-2}", emptyList(), "Bogabo.13", "Bogabo")).isFalse()
        // a low or a roman number may be a sequel, and the show without a number has none left out
        assertThat(differ("Bogabo 2 {tvdb-2}", emptyList(), "Bogabo", "Bogabo 2")).isTrue()
        assertThat(differ("Bogabo VI {tvdb-2}", emptyList(), "Bogabo", "Bogabo VI")).isTrue()
        assertThat(differ("Bogabo {tvdb-2}", emptyList(), "Bogabo", "Bogabo 5")).isTrue()
        assertThat(differ("Bogabo 5 {tvdb-2}", emptyList(), "Dobi", "Bogabo 5")).isTrue()
        assertThat(differ("Bogabo 5 {tvdb-2}", emptyList(), "Bogabo 6", "Bogabo 5")).isTrue()
    }

    @Test
    fun shouldTakeTheYearOfTheShowFolderAsTheSame() {
        assertThat(differ("Bogabo (2021) {tvdb-2}", emptyList(), "Bogabo", "Bogabo (2021)")).isFalse()
        assertThat(differ("Bogabo (2021) {tvdb-2}", emptyList(), "Bogabo.(2021)", "Bogabo")).isFalse()
        // the year of another show, or one the folder doesn't confirm
        assertThat(differ("Bogabo (2021) {tvdb-2}", emptyList(), "Bogabo", "Bogabo (2005)")).isTrue()
        assertThat(differ("Bogabo {tvdb-2}", emptyList(), "Bogabo", "Bogabo (2021)")).isTrue()
    }

    @Test
    fun shouldTakeNumeralsAsTheSame() {
        assertThat(differ("Dobi {tvdb-1}", emptyList(), "Dobi Third Nuk", "Dobi 3 Nuk")).isFalse()
        assertThat(differ("Dobi {tvdb-1}", emptyList(), "The Third Dobi", "3 Dobi")).isFalse()
        assertThat(differ("Dobi {tvdb-1}", emptyList(), "Dobi the III", "Dobi the 3")).isFalse()
    }

    @Test
    fun shouldTakeAShowNameWithADigitForAnotherWork() {
        assertThat(differ("Dobi {tvdb-3}", listOf("Dobi", "Dobi 2"), "Dobi 2", "Dobi")).isTrue()
        assertThat(differ("Dobi Nuk {tvdb-3}", listOf("Dobi Nuk", "Dobi Nuk Movie"), "Dobi Nuk Movie", "Dobi Nuk")).isTrue()
    }

    @Test
    fun shouldNotDecideAlternativeTitlesWithoutKnownLengths(@TempDir base: File) {
        val infos = mutableMapOf<String, VideoInfo>()
        val cleaner = DuplicateCleaner({ file -> infos[file.name]?.let { ProbeResult.Read(it) } ?: ProbeResult.Failed("timeout") }, probeThreads = 1)
        val show = File(base, "Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1").apply { mkdirs() }
        File(show, "Kolu Pabi.S01E01.mkv").writeText("x")
        File(show, "Kolu Pabi - Wobe Lada.S01E01.mkv").writeText("x")
        infos["Kolu Pabi.S01E01.mkv"] = VideoInfo("h264", 1920, 1080, 5_000_000, 1500.0)

        val result = cleaner.findDuplicates(base.path)

        assertThat(result.unsureGroups.single().reason).startsWith("different titles")
    }
}

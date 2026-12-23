package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

internal class LibraryBackupTest {

    private fun lines(vararg files: String) =
        LibraryBackup.textOf(LibraryBackup.entriesOf(files.toList()), LocalDate.of(2026, 1, 2)).lines().filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun `should write a movie once, whatever files it has`() {
        assertThat(
            lines(
                "Movies/O/Opave (2010) {tmdb-2}.1080p.mkv", "Movies/O/Opave (2010) {tmdb-2}.720p.mkv", "Movies/O/Opave (2010) {tmdb-2}.en.srt",
                "Movies/A/Arapef (2009) {TMDB-1}/Arapef.mkv", "Movies/B/Bogabo {tmdb-3}.mp4",
            )
        ).containsExactly("Movie | {tmdb-1} | Arapef (2009)", "Movie | {tmdb-3} | Bogabo", "Movie | {tmdb-2} | Opave (2010)")
    }

    @Test
    fun `should write the seasons of a series into one line`() {
        assertThat(
            lines(
                "Series-Shows/D/Dobi {tvdb-1}/Season 10/Dobi.S10E01.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E01.mkv",
                "Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E02.mkv", "Series-Shows/D/Dobi {tvdb-1}/Dobi.S03E01.mkv", "Series-Shows/D/Dobi {tvdb-1}/Dobi.S04E01.mkv",
            )
        ).containsExactly("Series | {tvdb-1} | S02-S04, S10 | Dobi")
    }

    @Test
    fun `should leave out titles without an id, other folders and what is no video`() {
        assertThat(
            lines(
                "Movies/K/Kevu (2001).mkv", "Series-Shows/K/Kevu/Season 1/Kevu.S01E01.mkv", "transfer/Lecu {tmdb-9}.mkv",
                "Movies/L/Lecu (2002) {tmdb-8}.en.srt",
            )
        ).isEmpty()
    }

    @Test
    fun `should not take specials and extras for a season`() {
        val show = "Series-Shows/D/Dobi {tvdb-1}"
        val extras = arrayOf("$show/Season 0/Dobi.S00E01.mkv", "$show/Featurettes/Dobi S05E01 Making of.mkv", "$show/Other/Dobi S06E01.mkv")

        assertThat(lines("$show/Season 1/Dobi.S01E01.mkv", *extras)).containsExactly("Series | {tvdb-1} | S01 | Dobi")
        assertThat(lines(*extras)).describedAs("the title isn't lost").containsExactly("Series | {tvdb-1} | all | Dobi")
    }

    @Test
    fun `should tell a movie and a series with the same number apart`() {
        assertThat(lines("Movies/A/Arapef (2009) {tmdb-1}.mkv", "Series-Shows/D/Dobi {tmdb-1}/Season 1/Dobi.S01E01.mkv"))
            .containsExactly("Movie | {tmdb-1} | Arapef (2009)", "Series | {tmdb-1} | S01 | Dobi")
    }

    @Test
    fun `should start with the date and what it has`() {
        val entries = LibraryBackup.entriesOf(listOf("Movies/A/Arapef (2009) {tmdb-1}.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 1/a.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 2/a.mkv"))

        assertThat(LibraryBackup.textOf(entries, LocalDate.of(2026, 1, 2)))
            .startsWith("# boat library backup, 2026-01-02\n# 1 movies, 1 series with 2 seasons\nMovie | ")
    }

    @Test
    fun `should read what it wrote`() {
        val entries = LibraryBackup.entriesOf(listOf(
            "Movies/E/École | 2 (2009) {tmdb-1}.mkv", "Series-Shows/D/Dobi (2017) {tvdb-1}/Season 2/a.mkv", "Series-Shows/D/Dobi (2017) {tvdb-1}/Season 3/a.mkv", "Series-Shows/K/Kevu {tvdb-2}/a.mkv",
        ))

        val parsed = LibraryBackup.parse("\uFEFF" + LibraryBackup.textOf(entries, LocalDate.of(2026, 1, 2)).replace("\n", "\r\n"))

        assertThat(parsed).isEqualTo(LibraryBackup.Parsed(entries, emptyList()))
        assertThat(parsed.entries.map { it.toMediaItem() }).containsExactly(
            MediaItem("École | 2", year = 2009, type = MediaType.Movie, id = "{tmdb-1}"),
            MediaItem("Dobi (2017)", type = MediaType.Series, id = "{tvdb-1}", season = 2),
            MediaItem("Dobi (2017)", type = MediaType.Series, id = "{tvdb-1}", season = 3),
            MediaItem("Kevu", type = MediaType.Series, id = "{tvdb-2}"),
        )
    }

    @Test
    fun `should tell the lines which are no entry and read each entry once`() {
        val bad = listOf("Arapef (2009)", "Movie | tmdb-1 | Arapef", "Series | {tvdb-1} | Dobi", "Series | {tvdb-1} | S00 | Dobi", "Movie | {tmdb-1} | {tmdb-1}",
            "Series | {tvdb-1} | S03-S01 | Dobi", "Series | {tvdb-1} | S01-S02-S03 | Dobi")

        val parsed = LibraryBackup.parse((bad + listOf("Movie | {tmdb-2} | Opave", "movie|{TMDB-2}|Opave", "")).joinToString("\n"))

        assertThat(parsed.unreadable).isEqualTo(bad)
        assertThat(parsed.entries).containsExactly(LibraryBackup.Entry(MediaType.Movie, "{tmdb-2}", "Opave"))
    }

    @Test
    fun `should read ranges and lists of seasons`() {
        fun seasons(text: String) = LibraryBackup.parse("Series | {tvdb-1} | $text | Dobi").entries.map { it.season }

        assertThat(seasons("S01-S03, S05")).containsExactly(1, 2, 3, 5)
        assertThat(seasons("s00 - s02,s02")).containsExactly(1, 2)
        assertThat(seasons("S07")).containsExactly(7)
        assertThat(seasons("all")).containsExactly(null)
    }
}

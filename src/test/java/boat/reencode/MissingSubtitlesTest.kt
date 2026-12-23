package boat.reencode

import boat.reencode.MissingSubtitles.Subtitle
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MissingSubtitlesTest {

    private fun streams(vararg subtitles: SubtitleStream) =
        MediaStreams("h264", 1920, 1080, 8_000_000, emptyList(), 2700.0, subtitles = subtitles.toList())

    private fun file(path: String, streams: MediaStreams?) = AnalysedFile(path, 1000, streams, if (streams == null) "Invalid data" else null)

    private val show = "Series-Shows/D/Dobi {tvdb-1}/Season 1"

    @Test
    fun `should take the subtitle tracks of the file and the subtitle files of the same name`() {
        val videos = MissingSubtitles.videos(
            listOf(
                file("$show/Dobi.S01E01.mkv", streams(SubtitleStream("subrip", "ger"), SubtitleStream("subrip", null, forced = true))),
                file("$show/Dobi.S01E02.mkv", streams()),
                file("$show/Dobi.S01E03.mkv", null),
                file("$show/Dobi.S01E04.mkv", null),
            ),
            listOf(
                "$show/Dobi.S01E02.en.srt", "$show/Subs/Dobi.S01E02.fre.forced.srt", "$show/Dobi.S01E03.srt",
                // another episode, and a subtitle of the episode which is in another folder
                "$show/Dobi.S01E05.en.srt", "Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S01E04.en.srt",
            ),
        )

        assertThat(videos.map { it.subtitles }).containsExactly(
            listOf(Subtitle("de", forced = false, external = false), Subtitle(null, forced = true, external = false)),
            listOf(Subtitle("en", forced = false, external = true), Subtitle("fr", forced = true, external = true)),
            listOf(Subtitle(null, forced = false, external = true)),
            null,
        )
    }

    @Test
    fun `should find the videos without subtitles, forced ones don't count`() {
        val videos = MissingSubtitles.videos(
            listOf(
                file("$show/Dobi.S01E01.mkv", streams(SubtitleStream("subrip", "eng"))),
                file("$show/Dobi.S01E02.mkv", streams(SubtitleStream("subrip", "eng", forced = true))),
                file("$show/Dobi.S01E03.mkv", streams()),
                file("$show/Dobi.S01E04.mkv", null),
                file("Series-Shows/K/Kebi/Kebi.S01E01.mkv", streams(SubtitleStream("subrip", "ger"))),
                file("Movies/A/Arapef (2009) {tmdb-5}.mkv", streams()),
            ),
            listOf("Series-Shows/K/Kebi/Kebi.S01E01.srt"),
        )

        val any = MissingSubtitles.groups(videos, language = null)

        assertThat(any.map { it.path }).containsExactly("Series-Shows/D/Dobi {tvdb-1}", "Movies/A/Arapef (2009) {tmdb-5}")
        assertThat(any[0].missing).containsExactly("$show/Dobi.S01E02.mkv", "$show/Dobi.S01E03.mkv")
        assertThat(any[0].unknown).containsExactly("$show/Dobi.S01E04.mkv")
        assertThat(any[0].videos).isEqualTo(4)
        assertThat(any[1].folder).isEqualTo("Movies/A")

        // a subtitle file without a language counts for any language
        val german = MissingSubtitles.groups(videos, language = "de")
        assertThat(german.map { it.path to it.missing.size }).containsExactly("Series-Shows/D/Dobi {tvdb-1}" to 3, "Movies/A/Arapef (2009) {tmdb-5}" to 1)
        assertThat(MissingSubtitles.languages(videos)).containsExactly("de", "en")
    }

    @Test
    fun `should take the language codes of the files`() {
        assertThat(listOf("eng", "en", "EN", "ger", "deu", "fre", "pob", "und", "english", null).map(MissingSubtitles::language))
            .containsExactly("en", "en", "en", "de", "de", "fr", null, null, null, null)
        assertThat(MissingSubtitles.languageName("de")).isEqualTo("German")
    }

    @Test
    fun `should find the subtitle files without a language and name them with one`() {
        val files = listOf("Movies/K/Kebi.mkv", "Movies/K/Dobi.De.mkv").map { AnalysedFile(it, 1, null) }
        val found = MissingSubtitles.withoutLanguage(files, listOf(
            "Movies/K/Kebi.srt", "Movies/K/Kebi.sdh.srt", "Movies/K/Kebi.en.srt", "Movies/K/Subs/Kebi.srt", "Movies/K/Other.srt", "Movies/K/Dobi.De.srt", "Movies/O/Kebi.srt"))

        assertThat(found.mapValues { it.value("ja") }).isEqualTo(mapOf(
            "Movies/K/Kebi.srt" to "Movies/K/Kebi.ja.srt", "Movies/K/Kebi.sdh.srt" to "Movies/K/Kebi.ja.sdh.srt",
            "Movies/K/Subs/Kebi.srt" to "Movies/K/Subs/Kebi.ja.srt", "Movies/K/Dobi.De.srt" to "Movies/K/Dobi.De.ja.srt"))
    }
}

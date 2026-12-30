package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SubtitleDuplicatesTest {

    private val movie = "Movies/O/Opave (2010) {tmdb-2}"
    private val season = "Series-Shows/D/Dobi {tvdb-1}/Season 1"

    @Test
    fun shouldFindTheSameLanguageUnderDifferentNames() {
        val result = SubtitleDuplicates.find(
            listOf("$movie.mkv", "$movie.en.srt", "$movie.eng.srt", "$movie.English.ass", "$movie.ger.srt",
                "$season/Dobi.S01E01.mkv", "$season/Dobi.S01E01.de.srt", "$season/Subs/Dobi.S01E01.ger.srt")
        )

        assertThat(result.duplicates.map { it.video to it.subtitles }).containsExactly(
            "$movie.mkv" to listOf("$movie.English.ass", "$movie.en.srt", "$movie.eng.srt"),
            "$season/Dobi.S01E01.mkv" to listOf("$season/Dobi.S01E01.de.srt", "$season/Subs/Dobi.S01E01.ger.srt"),
        )
        assertThat(result.leftovers).isEmpty()
    }

    @Test
    fun shouldLeaveOutTheSubtitlesWhichAreGone() {
        val result = SubtitleDuplicates.find(
            listOf("$movie.mkv", "$movie.en.idx", "$movie.en.sub", "$movie.eng.sup", "$movie.720p.en.sup")
        )
        assertThat(result.duplicates).hasSize(1)

        // the two files of the VobSub subtitle which is left are one
        val left = result.stillThere { it != "$movie.eng.sup" }

        assertThat(left.duplicates).isEmpty()
        assertThat(left.leftovers.map { it.subtitle }).containsExactly("$movie.720p.en.sup")
        assertThat(result.stillThere { false }).isEqualTo(SubtitleDuplicates.Result(emptyList(), emptyList()))
    }

    @Test
    fun shouldNotTakeOtherKindsOfSubtitlesForDuplicates() {
        val result = SubtitleDuplicates.find(
            listOf("$movie.mkv", "$movie.en.srt", "$movie.en.forced.srt", "$movie.en.sdh.srt", "$movie.en.commentary.srt",
                // a VobSub subtitle has two files, and it is a picture
                "$movie.en.idx", "$movie.en.sub",
                // the language isn't known
                "$movie.srt", "$movie.ass")
        )

        assertThat(result.duplicates).isEmpty()
        assertThat(result.leftovers).isEmpty()
    }

    @Test
    fun shouldKeepTheSubtitlesOfTwoReleasesWhichAreBothThere() {
        val result = SubtitleDuplicates.find(
            listOf("$movie.1080p.mkv", "$movie.1080p.en.srt", "$movie.720p.mkv", "$movie.720p.en.srt", "$movie.720p.dup1.mkv", "$movie.720p.dup1.en.srt")
        )

        assertThat(result).isEqualTo(SubtitleDuplicates.Result(emptyList(), emptyList()))
    }

    @Test
    fun shouldFindTheSubtitlesOfAReleaseWhichIsGone() {
        val result = SubtitleDuplicates.find(
            listOf("$movie.mkv", "$movie.en.srt", "$movie.dup1.eng.srt", "$movie.720p.de.srt",
                "$season/Dobi.S01E01.1080p.mkv", "$season/Dobi.S01E01.1080p.en.srt", "$season/Dobi.S01E01.720p.en.srt",
                // no video at all, that is an orphan
                "$season/Dobi.S01E02.en.srt")
        )

        assertThat(result.duplicates).isEmpty()
        assertThat(result.leftovers).containsExactly(
            SubtitleDuplicates.Leftover("$movie.720p.de.srt", null, video = "$movie.mkv"),
            SubtitleDuplicates.Leftover("$movie.dup1.eng.srt", "$movie.en.srt", video = "$movie.mkv"),
            SubtitleDuplicates.Leftover("$season/Dobi.S01E01.720p.en.srt", "$season/Dobi.S01E01.1080p.en.srt", video = "$season/Dobi.S01E01.1080p.mkv"),
        )
    }

    @Test
    fun shouldNameTheSubtitlesOfAnotherReleaseLikeTheOnlyVideo() {
        val video = "$season/Dobi.S01E01.1080p.mkv"
        fun targets(vararg files: String) = SubtitleDuplicates.find(files.toList()).leftovers.map { it.renameTo }

        assertThat(targets(video, "$season/Nuk.S01E01.720p.de.forced.srt", "$season/Nuk.S01E01.720p.idx", "$season/Nuk.S01E01.720p.srt"))
            .containsExactlyInAnyOrder("$season/Dobi.S01E01.1080p.de.forced.srt", "$season/Dobi.S01E01.1080p.idx", null)
        // it isn't known for which of the two it would be
        assertThat(targets(video, "$season/Dobi.S01E01.2160p.mkv", "$season/Nuk.S01E01.720p.de.srt")).containsExactly(null)
        // the name was taken since
        val result = SubtitleDuplicates.find(listOf(video, "$season/Nuk.S01E01.720p.de.srt"))
        assertThat(result.stillThere { true }.leftovers.single().renameTo).isNull()
    }
}

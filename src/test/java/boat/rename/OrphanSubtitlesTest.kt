package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class OrphanSubtitlesTest {

    private fun orphans(vararg files: String) = OrphanSubtitles.find(files.toList()).map { it.path to it.certain }

    @Test
    fun shouldKeepASubtitleOfAVideoWithTheSameNameWithoutItsLanguage() {
        assertThat(orphans(
            "Movies/M/Mock (2001) {tmdb-1}.1080p.x264.mkv", "Movies/M/Mock (2001) {tmdb-1}.1080p.x264.en.srt", "Movies/M/Mock (2001) {tmdb-1}.1080p.x264.de.forced.srt",
        )).isEmpty()
    }

    @Test
    fun shouldFindTheSubtitleOfAMovieWhichIsGone() {
        assertThat(orphans("Movies/M/Mock (2001) {tmdb-1}.1080p.x264.en.srt", "Movies/M/Other (2002) {tmdb-2}.mkv"))
            .containsExactly("Movies/M/Mock (2001) {tmdb-1}.1080p.x264.en.srt" to true)
    }

    @Test
    fun shouldKeepTheSubtitleOfAnotherReleaseOfTheSameMovie() {
        assertThat(orphans("Movies/M/Mock (2001) {tmdb-1}.2160p.x265.mkv", "Movies/M/Mock (2001) {tmdb-1}.1080p.x264.en.srt")).isEmpty()
    }

    @Test
    fun shouldFindTheSubtitleOfAnEpisodeWhichIsGone() {
        assertThat(orphans(
            "Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E01.1080p.mkv", "Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E01.720p.srt",
            "Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E02.720p.srt",
        )).containsExactly("Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E02.720p.srt" to true)
    }

    @Test
    fun shouldTakeTheVideosNextToASubsFolderForTheSubtitlesInIt() {
        assertThat(orphans("Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E01.mkv", "Series-Shows/M/Mock Show {tvdb-1}/Season 1/Subs/Mock Show.S01E01.srt")).isEmpty()
    }

    @Test
    fun shouldNotBeCertainIfTheVideosOfAShowHaveNoEpisodeNumbers() {
        assertThat(orphans("Series-Shows/M/Mock Show {tvdb-1}/Mock Pilot.mkv", "Series-Shows/M/Mock Show {tvdb-1}/Mock Show.S01E01.srt"))
            .containsExactly("Series-Shows/M/Mock Show {tvdb-1}/Mock Show.S01E01.srt" to false)
    }

    @Test
    fun shouldFindASubtitleWithAnOtherNameAsUnclearUnlessItsTitleIsInAVideoName() {
        assertThat(orphans(
            "Movies/M/Mock.Movie.2001.1080p.mkv", "Movies/M/Mock.Movie.2001.BrRip.YIFY.srt", "Movies/M/01 Some Pack 2014 English.srt",
        )).containsExactly("Movies/M/01 Some Pack 2014 English.srt" to false)
    }
}

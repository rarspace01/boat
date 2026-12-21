package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SubtitleQueriesTest {

    private val imdbIds = mutableListOf<String>()
    private fun of(path: String, imdbId: String? = "tt0000042") = SubtitleQueries.of(path) { imdbIds += it; imdbId }

    @Test
    fun `should tell movies and episodes by the id of their folder`() {
        assertThat(of("Movies/K/Kebi (2001) {tmdb-5}/Kebi (2001).mkv")).isEqualTo(SubtitleQuery.Movie(5))
        assertThat(of("Series-Shows/A/Arapef {tmdb-77}/Season 2/Arapef.S02E10.1080p.mkv")).isEqualTo(SubtitleQuery.EpisodeByTmdb(77, 2, 10))
        assertThat(of("Series-Shows/D/Dobi {tvdb-123}/Season 1/Dobi - s01e03 - Pilot.mkv")).isEqualTo(SubtitleQuery.EpisodeByTvdb(123, 1, 3, "tt0000042"))
        assertThat(imdbIds).containsExactly("tvdb-123")
    }

    @Test
    fun `should have no query without an id or an episode of TVDB`() {
        assertThat(of("Movies/K/Kebi (2001)/Kebi.mkv")).isNull()
        // the id of the file name doesn't count, only of the folders
        assertThat(of("Movies/Kebi {tmdb-5}.mkv")).isNull()
        assertThat(of("Movies/K/Kebi {tvdb-9}/Kebi.mkv")).isNull()
        // Subvault knows the TVDB id, OpenSubtitles is only asked with the IMDb id
        assertThat(of("Series-Shows/D/Dobi {tvdb-123}/Season 1/Dobi.S01E03.mkv", imdbId = null)).isEqualTo(SubtitleQuery.EpisodeByTvdb(123, 1, 3, null))
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.EpisodeByTvdb(123, 1, 3, null), listOf("en"))).isNull()
        assertThat(OpenSubtitles.idSearchUrl(SubtitleQuery.EpisodeByTvdb(123, 1, 3, "tt0000042"), listOf("en"))).contains("parent_imdb_id=42", "season_number=1")
    }

    @Test
    fun `should find the release most like the video`() {
        val video = "Dobi.S01E02.1080p.WEB.h264-GRP.mkv"

        val sameGroup = SubtitleQueries.similarity(video, "Dobi.S01E02.1080p.WEB.h264-GRP")
        val sameSource = SubtitleQueries.similarity(video, "Dobi.S01E02.720p.WEB-OTHER")
        val other = SubtitleQueries.similarity(video, "Dobi.S01E02.720p.HDTV-OTHER")

        assertThat(sameGroup).isGreaterThan(sameSource)
        assertThat(sameSource).isGreaterThan(other)
        assertThat(SubtitleQueries.similarity(video, null)).isZero()
    }
}

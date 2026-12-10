package boat

import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ContentRenamerSuggestionTest {

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    private fun givenSearchResult(item: MediaItem) {
        every { mediaProxyService.search(any(), any<MediaType>()) } returns listOf(item)
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns listOf(item)
    }

    @Test
    fun shouldSearchAMovieAgainInsteadOfTrustingItsId() {
        givenSearchResult(MediaItem("Mock Title", year = 2001, type = MediaType.Movie, id = "{tmdb-2}"))

        val suggestion = contentRenamer.suggestRename("Movies/M/Mock Title (2001) {tmdb-1}.1080p.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Movies/M/Mock Title (2001) {tmdb-2}.1080p.mkv")
        assertThat(suggestion.isUnsure).isFalse
        verify(exactly = 0) { mediaProxyService.findByRemoteMediaId(any(), any(), any()) }
    }

    @Test
    fun shouldSuggestTheLibraryPathOfAnEpisode() {
        givenSearchResult(MediaItem("Mock Show", year = 2001, type = MediaType.Series, id = "{tvdb-2}"))

        val suggestion = contentRenamer.suggestRename("Series-Shows/M/Mock Show {tvdb-1}/Season 1/Mock Show.S01E02.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/M/Mock Show {tvdb-2}/Season 1/Mock Show.S01E02.mkv")
    }

    @Test
    fun shouldTellIfNothingIsFound() {
        val suggestion = contentRenamer.suggestRename("Movies/M/Mock Title (2001).mkv")

        assertThat(suggestion.targetPath).isNull()
        assertThat(suggestion.problem).contains("nothing found")
    }

    @Test
    fun shouldNotTakeAMovieWithExtraWordAtTheStartOfItsTitleForAnExtra() {
        givenSearchResult(MediaItem("Mock Interview", year = 1994, type = MediaType.Movie, id = "{tmdb-628}"))

        val suggestion = contentRenamer.suggestRename("Movies/I/Interview.with.the.Mock.1994.1080p.BluRay.x264.YIFY.mp4")

        assertThat(suggestion.targetPath).isEqualTo("Movies/M/Mock Interview (1994) {tmdb-628}.1080p.x264.mp4")
    }
}

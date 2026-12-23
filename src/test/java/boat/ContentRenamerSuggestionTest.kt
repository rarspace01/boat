package boat

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import boat.rename.ContentRenamer
import boat.rename.MediaNameParser
import boat.rename.SubtitleLanguageDetectorTest
import org.junit.jupiter.api.io.TempDir
import java.io.File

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
    fun shouldFindAMovieNamedByTheYearItWasInTheTheatersAgain() {
        val original = MediaItem("Mock Title", year = 1979, type = MediaType.Movie, id = "{tmdb-28}")
        every { mediaProxyService.search("Mock Title", MediaType.Movie) } returns listOf(original)
        every { mediaProxyService.isRereleasedIn(original, 2001) } returns true

        val suggestion = contentRenamer.suggestRename("Movies/M/Mock.Title.2001.1080p.BluRay.x264.DL.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Movies/M/Mock Title (1979) {tmdb-28}.1080p.x264.mkv")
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

    @Test
    fun shouldRenameAMovieReleasedTogetherWithItsExtras() {
        givenSearchResult(MediaItem("Mock Title", year = 1960, type = MediaType.Movie, id = "{tmdb-1}"))

        for (extras in listOf(
            ".+.Extras.", ".with.Extras.", " + Bonus ", " with Sample ", ".and.Trailer.", " +Extras ", " & Extras ", ".incl.Extras.", " with Sample and Featurettes ",
        )) {
            val suggestion = contentRenamer.suggestRename("Movies/M/Mock.Title.(1960)$extras(1080p.BluRay.x265.HEVC.10bit).mkv")

            assertThat(suggestion.targetPath).describedAs(extras).isEqualTo("Movies/M/Mock Title (1960) {tmdb-1}.1080p.x265.mkv")
        }
    }

    @Test
    fun shouldKeepTheNameOfAnExtraOfAMovie() {
        givenSearchResult(MediaItem("Mock Title", year = 1960, type = MediaType.Movie, id = "{tmdb-1}"))

        for (name in listOf("Mock.Title.(1960).Extras.1080p.mkv", "Mock+Title+1960+Extras.mkv", "Mock Title (1960) Trailer + Extras.mkv",
            "Mock.Title.1960.Sample.mkv", "Mock Title (1960) Sample & Trailer.mkv")) {
            val suggestion = contentRenamer.suggestRename("Movies/M/$name")

            assertThat(suggestion.targetPath).isEqualTo("Movies/M/$name")
            assertThat(suggestion.isExtra).describedAs(name).isTrue
        }
    }

    @Test
    fun shouldTellThatAMovieSubtitleWithoutLanguageKeepsItsName() {
        givenSearchResult(MediaItem("Mock Title", year = 1998, type = MediaType.Movie, id = "{tmdb-1}"))

        val withoutLanguage = contentRenamer.suggestRename("Movies/M/Mock.Title.1998.1080p.BrRip.x264.YIFY.srt")
        assertThat(withoutLanguage.targetPath).isEqualTo("Movies/M/Mock.Title.1998.1080p.BrRip.x264.YIFY.srt")
        assertThat(withoutLanguage.isSubtitleWithoutLanguage).isTrue

        val withLanguage = contentRenamer.suggestRename("Movies/M/Mock.Title.1998.1080p.BrRip.x264.YIFY.en.srt")
        assertThat(withLanguage.targetPath).isEqualTo("Movies/M/Mock Title (1998) {tmdb-1}.1080p.x264.en.srt")
        assertThat(withLanguage.isSubtitleWithoutLanguage).isFalse
    }

    @Test
    fun shouldSuggestTheLanguageOfTheTextOfAMovieSubtitle(@TempDir library: File) {
        givenSearchResult(MediaItem("Mock Title", year = 1998, type = MediaType.Movie, id = "{tmdb-1}"))
        val subtitle = File(library, "Mock.Title.1998.1080p.x264.forced.srt")
        subtitle.writeText(SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.GERMAN))

        val suggestion = contentRenamer.suggestRename("Movies/M/${subtitle.name}", content = subtitle)

        assertThat(suggestion.targetPath).isEqualTo("Movies/M/Mock Title (1998) {tmdb-1}.1080p.x264.de.forced.srt")
        assertThat(suggestion.isSubtitleWithoutLanguage).isFalse
    }

    @Test
    fun shouldRenameTheMovieOfAFolderWithItsExtras() {
        givenSearchResult(MediaItem("Mock Title", year = 1960, type = MediaType.Movie, id = "{tmdb-1}"))

        for (folder in listOf("Mock Title (1960) + Extras", "Mock.Title.1960.1080p.with.Sample", "Mock Collection/Mock Title (1960) & Extras")) {
            val suggestion = contentRenamer.suggestRename("Movies/M/$folder/Mock.Title.1960.1080p.mkv")

            assertThat(suggestion.targetPath).describedAs(folder).isEqualTo("Movies/M/Mock Title (1960) {tmdb-1}.1080p.mkv")
            assertThat(suggestion.isExtra).isFalse
        }
    }

    @Test
    fun shouldNotTakeTheExtrasNextToTheMovieForTheMovie() {
        givenSearchResult(MediaItem("Mock Title", year = 1960, type = MediaType.Movie, id = "{tmdb-1}"))

        for (folder in listOf("Mock Title (1960) + Extras", "Mock Title (1960) with Sample")) {
            for (name in listOf("Making of.mkv", "Mock Title 1960 Making of.mkv", "Mock Title Trailer.mkv", "The Costumes.mkv", "Mock.Title.1960.Deleted.mkv")) {
                assertThat(contentRenamer.suggestRename("Movies/M/$folder/$name").targetPath).describedAs("$folder/$name")
                    .satisfiesAnyOf({ assertThat(it).isNull() }, { assertThat(it).endsWith("/$name") })
            }
        }
    }

    @Test
    fun shouldFindAMovieWrittenWithoutThePossessiveApostropheAndWithADigit() {
        val item = MediaItem("Ocean's Eight", year = 2018, type = MediaType.Movie, id = "{tmdb-1}")
        every { mediaProxyService.search(any(), any<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns emptyList()
        every { mediaProxyService.search("Ocean's 8", any<MediaType>()) } returns listOf(item)
        every { mediaProxyService.search("Ocean's 8", any<Int>(), any()) } returns listOf(item)

        val withoutYear = contentRenamer.suggestRename("Movies/O/Oceans 8 [4K UHDremux][2160p][HDR][ES-EN].mkv")
        val withYear = contentRenamer.suggestRename("Movies/O/Oceans.8.2018.1080p.BluRay.x264.[1.7GB].[Oceans.Eight].mp4")

        assertThat(withoutYear.mediaItem).isEqualTo(item)
        assertThat(withYear.mediaItem).isEqualTo(item)
    }

    @Test
    fun shouldNotTakeTheColourSpaceForTheReleaseYear() {
        val item = MediaItem("Mock Story", year = 2016, type = MediaType.Movie, id = "{tmdb-5}")
        every { mediaProxyService.search(any(), any<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns emptyList()
        every { mediaProxyService.search("Mock Story", 2016, any()) } returns listOf(item)
        every { mediaProxyService.search("Mock Story", any<MediaType>()) } returns listOf(item)

        val suggestion = contentRenamer.suggestRename("Movies/M/Mock.Story.2016.4K.HDR.10bit.BT2020.Chroma.422.mp4")
        val withoutYear = contentRenamer.suggestRename("Movies/M/Mock.Story.4K.HDR.10bit.BT.2020.Chroma.422.mp4")

        assertThat(suggestion.mediaItem).isEqualTo(item)
        assertThat(withoutYear.mediaItem).isEqualTo(item)
        assertThat(MediaNameParser.extractYear("Movies/M/Mock.Story.4K.BT2020.mp4")).isNull()
    }

    @Test
    fun shouldFindAMovieByAnAlternativeTitleReleasedTwoYearsApart() {
        val item = MediaItem("Tell Your Children", year = 1938, type = MediaType.Movie, id = "{tmdb-7}")
        val other = MediaItem("Mock Madness: The Musical", year = 2006, type = MediaType.Movie, id = "{tmdb-8}")
        every { mediaProxyService.search(any(), any<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns emptyList()
        every { mediaProxyService.search("Mock Madness", any<MediaType>()) } returns listOf(other, item)

        val suggestion = contentRenamer.suggestRename("Movies/M/Mock.Madness.1936.1080p.AMZN.WEBRip.DDP2.0.x264-SiGMA.mkv")

        assertThat(suggestion.mediaItem).isEqualTo(item)
    }

    @Test
    fun shouldFindAMovieWithAmpersandInItsTitleForAnAnd() {
        val item = MediaItem("Mr. & Mrs. Mock", year = 1941, type = MediaType.Movie, id = "{tmdb-9}")
        every { mediaProxyService.search(any(), any<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns emptyList()
        every { mediaProxyService.search("Mr & Mrs Mock", 1941, any()) } returns listOf(item)

        val suggestion = contentRenamer.suggestRename("Movies/M/Mr.And.Mrs.Mock.1941.720p.WEB-DL.H264-brento [PublicHD].mkv")

        assertThat(suggestion.mediaItem).isEqualTo(item)
    }
}

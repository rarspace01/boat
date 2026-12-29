package boat.rename

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/**
 * The library folders which tell a series from a movie, the files the renaming leaves alone, the release year of a
 * movie, named seasons, and runs whose moves fail.
 */
internal class ContentRenamerPathsTest {

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    private val show = MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}")
    private val movie = MediaItem("Tabopi Dedu", year = 2004, type = MediaType.Movie, id = "{tmdb-7}")

    private fun found(item: MediaItem) {
        every { mediaProxyService.search(any(), any<MediaType>()) } returns listOf(item)
        every { mediaProxyService.search(any(), any<Int>(), any()) } returns listOf(item)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Series", "TV", "Shows", "Anime", "Cartoons"])
    fun shouldTakeTheFilesOfASeriesFolderAsEpisodes(folder: String) {
        found(show)

        val suggestion = contentRenamer.suggestRename("$folder/Kolu Pabi/Kolu.Pabi.S01E02.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1/Kolu Pabi.S01E02.mkv")
    }

    @ParameterizedTest
    @ValueSource(strings = ["Films", "Documentaries"])
    fun shouldTakeTheFilesOfAMovieFolderAsMovies(folder: String) {
        found(movie)

        val suggestion = contentRenamer.suggestRename("$folder/Tabopi.Dedu.2004.1080p.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.mkv")
    }

    @Test
    fun shouldKeepTheMarkOfADubbedVersion() {
        found(movie)
        assertThat(contentRenamer.suggestRename("Movies/T/Tabopi.Dedu.2004.German.1080p.WEB.dub-de.mp4").targetPath)
            .isEqualTo("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.dub-de.mp4")
        assertThat(contentRenamer.suggestRename("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.dub-de.mp4").targetPath)
            .isEqualTo("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.dub-de.mp4")
        assertThat(contentRenamer.suggestRename("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.dub-de.de.srt").targetPath)
            .isEqualTo("Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p.dub-de.de.srt")
        found(show)
        assertThat(contentRenamer.suggestRename("Series/Kolu Pabi/Kolu.Pabi.S01E02.German.1080p.WEB.dub-de.mp4").targetPath)
            .isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1/Kolu Pabi.S01E02.1080p.dub-de.mp4")
    }

    @Test
    fun shouldRenameAMovieWhoseTitleHoldsTheWordOfAnExtra() {
        found(MediaItem("The Bogabo Interview", year = 2014, type = MediaType.Movie, id = "{tmdb-3}"))

        val suggestion = contentRenamer.suggestRename("Movies/B/The.Bogabo.Interview.1080p.mp4")

        assertThat(suggestion.targetPath).isEqualTo("Movies/B/The Bogabo Interview (2014) {tmdb-3}.1080p.mp4")
    }

    @Test
    fun shouldKeepTheNameOfAnExtraOfAMovieWhoseTitleHoldsTheWordOfAnotherExtra() {
        val item = MediaItem("The Bogabo Interview", year = 2014, type = MediaType.Movie, id = "{tmdb-3}")

        assertThat(LibraryPaths.getTargetFile(File("The.Bogabo.Interview.Trailer.mp4"), item, "The Bogabo Interview", null, null, "/Library"))
            .isEqualTo("/Library/Movies/B/The.Bogabo.Interview.Trailer.mp4")
    }

    /** A movie at the movie search only, nothing at the series search. */
    private fun foundOnlyAsMovie(item: MediaItem) {
        every { mediaProxyService.search(any(), any<MediaType>()) } answers { if (secondArg<MediaType?>() == MediaType.Movie) listOf(item) else emptyList() }
        every { mediaProxyService.search(any(), any<Int>(), any()) } answers { if (thirdArg<MediaType?>() == MediaType.Movie) listOf(item) else emptyList() }
    }

    @Test
    fun shouldFindAMovieReleasePutIntoTheFolderOfAShow() {
        foundOnlyAsMovie(MediaItem("Kapodo 2", year = 1990, type = MediaType.Movie, id = "{tmdb-9}"))

        val suggestion = contentRenamer.suggestRename(
            "Series-Shows/L/Lapa Vemu/Kapodo 2 1990 BluRay 720p DTS x264-MgB [ETRG].mkv", listOf("Lapa Vemu S01E01.mkv")
        )

        assertThat(suggestion.targetPath).isEqualTo("Movies/K/Kapodo 2 (1990) {tmdb-9}.720p.x264.mkv")
    }

    @Test
    fun shouldNotLookForAnEpisodeOrAFileWithoutYearAsMovie() {
        foundOnlyAsMovie(MediaItem("Kapodo 2", year = 1990, type = MediaType.Movie, id = "{tmdb-9}"))

        assertThat(contentRenamer.suggestRename("Series-Shows/L/Lapa Vemu/Kapodo 2 1990.S01E02.720p.mkv").targetPath).isNull()
        assertThat(contentRenamer.suggestRename("Series-Shows/L/Lapa Vemu/Kapodo 2 BluRay 720p.mkv").targetPath).isNull()
        io.mockk.verify(exactly = 0) { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) }
    }

    @Test
    fun shouldKeepAShowNamedWithAYearASeries() {
        found(MediaItem("Lapa Vemu", year = 1990, type = MediaType.Series, id = "{tvdb-8}"))

        val suggestion = contentRenamer.suggestRename("Series-Shows/L/Lapa Vemu/Lapa Vemu 1990 720p.mkv")

        assertThat(suggestion.mediaItem?.type).isEqualTo(MediaType.Series)
        io.mockk.verify(exactly = 0) { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) }
    }

    @Test
    fun shouldTakeAFileWithAnEpisodeOutsideOfTheLibraryFoldersAsEpisode() {
        found(show)

        val suggestion = contentRenamer.suggestRename("incoming/Kolu.Pabi.S01E02.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1/Kolu Pabi.S01E02.mkv")
    }

    @Test
    fun shouldLeaveTheExtrasOfAMovieAlone() {
        found(movie)

        assertThat(contentRenamer.suggestRename("Movies/Tabopi.Dedu.2004.Extras/Tabopi Dedu.mkv").problem)
            .isEqualTo("the renaming leaves this file alone: extras")
        assertThat(contentRenamer.suggestRename("Movies/Tabopi Dedu (2004)/Tabopi Dedu-trailer.mkv").problem)
            .isEqualTo("the renaming leaves this file alone: extras")
    }

    @Test
    fun shouldOnlyCreateTheSiblingsInTheFolderOfTheFile() {
        found(show)

        val suggestion = contentRenamer.suggestRename(
            "Series/Kolu Pabi/Kolu.Pabi.S01E02.mkv", listOf("Kolu.Pabi.S01E03.mkv", "../escape.mkv", ".", "..")
        )

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1/Kolu Pabi.S01E02.mkv")
    }

    @Test
    fun shouldNameAMovieByTheYearOfItsPremiere() {
        found(movie)
        every { mediaProxyService.theatricalYearsOf(any()) } returns listOf(2005, 2003)

        assertThat(contentRenamer.suggestRename("Movies/Tabopi.Dedu.2005.mkv").targetPath).isEqualTo("Movies/T/Tabopi Dedu (2003) {tmdb-7}.mkv")
        // another year is another movie with the same name
        assertThat(contentRenamer.suggestRename("Movies/Tabopi.Dedu.2004.mkv").targetPath).isEqualTo("Movies/T/Tabopi Dedu (2004) {tmdb-7}.mkv")
    }

    @Test
    fun shouldTakeTheYearOfTheShowIfThePathHasNone() {
        found(MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}"))

        assertThat(contentRenamer.suggestRename("Series/Kolu Pabi/Kolu.Pabi.S01E02.mkv").mediaItem?.year).isEqualTo(2001)
    }

    @Test
    fun shouldKeepTheSeasonIfTheNamesOfTheSeasonsCannotBeRead() {
        found(show)
        every { mediaProxyService.seasonNames(any()) } throws IllegalStateException("offline")

        val suggestion = contentRenamer.suggestRename("Series/Kolu Pabi/Kolu Pabi Wobe Lada.S01E02.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1/Kolu Pabi Wobe Lada.S01E02.mkv")
    }

    @Test
    fun shouldTakeTheSeasonNamedByTheTitle() {
        found(show)
        every { mediaProxyService.seasonNames("{tvdb-5}") } returns mapOf(1 to "Kolu Pabi", 2 to "Wobe Lada")

        val suggestion = contentRenamer.suggestRename("Series/Kolu Pabi/Kolu Pabi Wobe Lada.S01E02.mkv")

        assertThat(suggestion.targetPath).isEqualTo("Series-Shows/K/Kolu Pabi {tvdb-5}/Season 2/Kolu Pabi Wobe Lada.S02E02.mkv")
    }

    @Test
    fun shouldNotLookUpTheSeasonNamesOfAShowWithoutId() {
        found(MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series))

        contentRenamer.suggestRename("Series/Kolu Pabi/Kolu Pabi Wobe Lada.S01E02.mkv")

        io.mockk.verify(exactly = 0) { mediaProxyService.seasonNames(any()) }
    }

    @Test
    fun shouldReportAMoveWhichFails(@TempDir tempDir: File) {
        found(movie)
        val incoming = File(tempDir, "incoming/Movies").apply { mkdirs() }
        File(incoming, "Tabopi.Dedu.2004.mkv").writeText("movie")
        // the target folder is a file, nothing can be moved into it
        val library = File(tempDir, "Library").apply { mkdirs() }
        File(library, "Movies").writeText("not a folder")
        val log = File(tempDir, "rename.log")

        val result = contentRenamer.processFilesFromDirectory(incoming.path, log, isTestRun = false, basePath = library.path)

        assertThat(result.failed).hasSize(1)
        assertThat(result.moves).isEmpty()
        assertThat(log.readText()).contains("Failed to move:")
        assertThat(File(incoming, "Tabopi.Dedu.2004.mkv")).exists()
    }

    @Test
    fun shouldNotMarkAFileWhichIsNoVideoAsDuplicate(@TempDir tempDir: File) {
        found(movie)
        val incoming = File(tempDir, "incoming/Movies").apply { mkdirs() }
        File(incoming, "Tabopi.Dedu.2004.srt").writeText("subtitle without a language")
        val library = File(tempDir, "Library")
        File(library, "Movies/T/Tabopi.Dedu.2004.srt").apply { parentFile.mkdirs(); writeText("taken") }
        val log = File(tempDir, "rename.log")

        // without a language it keeps its name, and is no subtitle which gets a ".dup1"
        val result = contentRenamer.processFilesFromDirectory(incoming.path, log, isTestRun = false, basePath = library.path)

        assertThat(result.collisions).hasSize(1)
        assertThat(log.readText()).contains("Not moved, target exists:")
    }

    @Test
    fun shouldNameAMovieSubtitleByTheLanguageOfItsText(@TempDir tempDir: File) {
        found(movie)
        val incoming = File(tempDir, "incoming/Movies").apply { mkdirs() }
        File(incoming, "Tabopi.Dedu.2004.1080p.mkv").writeText("movie")
        File(incoming, "Tabopi.Dedu.2004.1080p.srt").writeText(SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.ENGLISH))
        val library = File(tempDir, "Library").apply { mkdirs() }

        val result = contentRenamer.processFilesFromDirectory(incoming.path, null, isTestRun = false, basePath = library.path)

        val video = result.moves.single { it.target.extension == "mkv" }.target
        assertThat(File(video.parentFile, video.nameWithoutExtension + ".en.srt")).exists()
    }

    /** The names of the subtitles a run puts next to the video of the [files] (path to text), which are in one release. */
    private fun subtitlesNextToTheVideo(tempDir: File, folder: String, files: Map<String, String>): List<String> {
        files.forEach { (path, text) -> File(tempDir, "incoming/$folder/$path").apply { parentFile.mkdirs() }.writeText(text) }
        val library = File(tempDir, "Library").apply { mkdirs() }

        val result = contentRenamer.processFilesFromDirectory(File(tempDir, "incoming").path, null, isTestRun = false, basePath = library.path)

        val video = result.moves.single { it.target.extension == "mkv" }.target
        return video.parentFile.list()!!.filter { it != video.name }.onEach { assertThat(it).startsWith(video.nameWithoutExtension) }
            .map { it.removePrefix(video.nameWithoutExtension) }
    }

    @Test
    fun shouldPutTheSubtitlesNextToTheEpisodeWithTheirLanguage(@TempDir tempDir: File) {
        found(show)
        val names = subtitlesNextToTheVideo(tempDir, "Series/Kolu.Pabi.S01.1080p", mapOf(
            "Kolu.Pabi.S01E02.1080p.mkv" to "video",
            "Kolu.Pabi.S01E02.1080p.srt" to SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.GERMAN),
            "Subs/Kolu.Pabi.S01E02.1080p.srt" to SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.JAPANESE),
            "Subs/Kolu.Pabi.S01E02.1080p/2_English.srt" to "",
            "Subs/Kolu.Pabi.S01E02.1080p/3_English.forced.srt" to "",
            "Subs/Danish/Kolu.Pabi.S01E02.1080p.idx" to "",
            "Subs/Danish/Kolu.Pabi.S01E02.1080p.sub" to "",
            "Subs/Simplified Chinese/Kolu.Pabi.S01E02.1080p.ass" to "",
        ))

        assertThat(names).containsExactlyInAnyOrder(".de.srt", ".ja.srt", ".en.srt", ".en.forced.srt", ".da.idx", ".da.sub", ".zh.ass")
    }

    @Test
    fun shouldPutTheSubtitlesOfALanguageFolderNextToTheMovie(@TempDir tempDir: File) {
        found(movie)
        val names = subtitlesNextToTheVideo(tempDir, "Movies/Tabopi.Dedu.2004.1080p", mapOf(
            "Tabopi.Dedu.2004.1080p.mkv" to "video",
            "Subs/Danish/Tabopi.Dedu.2004.1080p.idx" to "",
            "Subs/Tabopi.Dedu.2004.1080p.srt" to SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.KOREAN),
        ))

        assertThat(names).containsExactlyInAnyOrder(".da.idx", ".ko.srt")
    }

    @Test
    fun shouldNameASubtitleLikeItsVideo(@TempDir tempDir: File) {
        found(show)
        val names = subtitlesNextToTheVideo(tempDir, "Series/Kolu Pabi", mapOf(
            "Season 1/Kolu.Pabi.S01E02.1080p.x265.mkv" to "video",
            "Subs/Kolu.Pabi.S01E02.en.srt" to "",
            "Subs/Kolu.Pabi.S01E02.720p.de.srt" to "",
            "Season 1/Kolu.Pabi.S01E02.srt" to "",
        ))

        assertThat(names).containsExactlyInAnyOrder(".en.srt", ".de.srt", ".srt")
    }

    @Test
    fun shouldNameASubtitleLikeTheVideoWhichIsInTheLibraryAlready(@TempDir library: File) {
        found(movie)
        val folder = File(library, "Movies/T").apply { mkdirs() }
        val stem = "Tabopi Dedu (2004) {tmdb-7}"
        File(folder, "$stem.1080p.mkv").writeText("video")
        val subtitle = File(folder, "Tabopi.Dedu.2004.en.srt").apply { writeText("") }

        assertThat(contentRenamer.suggestRename("Movies/T/${subtitle.name}", listOf(subtitle.name), subtitle).targetPath).isEqualTo("Movies/T/$stem.1080p.en.srt")
        assertThat(contentRenamer.suggestRename("Movies/T/${subtitle.name}", listOf(subtitle.name, "$stem.1080p.mkv")).targetPath)
            .isEqualTo("Movies/T/$stem.1080p.en.srt")

        // there is one already, it isn't replaced
        File(folder, "$stem.1080p.en.srt").writeText("first")
        val result = contentRenamer.processFilesFromDirectory(folder.path, null, isTestRun = false, basePath = library.path)
        assertThat(result.moves.map { it.target.name }).containsExactly("$stem.en.srt")
    }

    @Test
    fun shouldNameASubtitleLikeTheVideoOfItsRelease() {
        val season = File("/Library/Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1")
        fun video(source: String, target: String) = SubtitlePlacement.Video(File(source), File(season, target))
        val large = video("/in/A/Kolu.Pabi.S01E02.mkv", "Kolu Pabi.S01E02.1080p.mkv")
        val small = video("/in/B/Kolu.Pabi.S01E02.mkv", "Kolu Pabi.S01E02.720p.mkv")
        val other = video("/in/B/Kolu.Pabi.S01E03.mkv", "Kolu Pabi.S01E03.720p.mkv")
        fun place(source: String, target: String) =
            SubtitlePlacement.nextToVideo(File(source), File(season, target), "en", listOf(large, small, other))?.name

        assertThat(place("/in/B/Subs/2_English.srt", "Kolu Pabi.S01E02.en.srt")).isEqualTo("Kolu Pabi.S01E02.720p.en.srt")
        assertThat(place("/in/C/x.srt", "Kolu Pabi.S01E02.1080p.en.srt")).isEqualTo("Kolu Pabi.S01E02.1080p.en.srt")
        // nothing tells which of the two it is
        assertThat(place("/in/C/x.srt", "Kolu Pabi.S01E02.en.srt")).isNull()
        assertThat(place("/in/C/x.srt", "Kolu Pabi.S01E04.en.srt")).isNull()
    }

    @Test
    fun shouldTakeTheTextOfAnEpisodeBeforeALanguageInTheTitle(@TempDir tempDir: File) {
        found(MediaItem("Danish Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}"))
        val text = File(tempDir, "text.srt").apply { writeText(SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.ENGLISH)) }

        val suggestion = contentRenamer.suggestRename("Series/Danish Pabi/Danish.Pabi.S01E02.srt", content = text)

        assertThat(suggestion.targetPath).endsWith("S01E02.en.srt")
    }

    @Test
    fun shouldNotTakeATitleForALanguage(@TempDir folder: File) {
        val subtitle = File(folder, "Danish/Danish.sub").apply { parentFile.mkdirs(); writeText("") }
        assertThat(FileAttributes.subtitleLanguage(subtitle, isEpisode = false)).isEqualTo("da")
        File(folder, "Danish/Danish.mkv").writeText("video")
        assertThat(FileAttributes.subtitleLanguage(subtitle, isEpisode = false)).isNull()
        assertThat(FileAttributes.subtitleLanguage(File("The Danish Kabomu/The.Danish.Kabomu.sub"), isEpisode = false)).isNull()
        assertThat(FileAttributes.subtitleLanguage(File("Subs/Spanish (Latin American).sub"), isEpisode = false)).isEqualTo("es")
    }

    @Test
    fun shouldLogTheSkippedFilesAndRemoveTheFoldersItEmptied(@TempDir tempDir: File) {
        found(movie)
        val incoming = File(tempDir, "incoming/Movies").apply { mkdirs() }
        File(incoming, "Tabopi Dedu (2004)/Tabopi.Dedu.2004.mkv").apply { parentFile.mkdirs(); writeText("movie") }
        File(incoming, "notes.txt").writeText("no media")
        val library = File(tempDir, "Library").apply { mkdirs() }
        val log = File(tempDir, "rename.log")

        val result = contentRenamer.processFilesFromDirectory(incoming.path, log, isTestRun = false, basePath = library.path)

        assertThat(result.moves).hasSize(1)
        assertThat(File(incoming, "Tabopi Dedu (2004)")).doesNotExist()
        assertThat(log.readText()).contains("skipped, no media file", "Removed empty folder")
    }

    @Test
    fun shouldRunWithoutLog(@TempDir tempDir: File) {
        found(movie)
        val incoming = File(tempDir, "incoming/Movies").apply { mkdirs() }
        File(incoming, "Tabopi.Dedu.2004.mkv").writeText("movie")

        val result = contentRenamer.processFilesFromDirectory(incoming.path, isTestRun = true, basePath = File(tempDir, "Library").path)

        assertThat(result.moves.single().target.name).isEqualTo("Tabopi Dedu (2004) {tmdb-7}.mkv")
        assertThat(contentRenamer.processFilesFromDirectory(File(tempDir, "missing").path).filesChecked).isZero
    }

    @Test
    fun shouldOnlyAddTheLanguageToASubtitleWhichHasAnId(@TempDir library: File) {
        val folder = File(library, "Movies/T").apply { mkdirs() }
        fun write(name: String, text: String) = File(folder, name).writeText(text)
        val german = SubtitleLanguageDetectorTest.srt(SubtitleLanguageDetectorTest.GERMAN)
        write("Tabopi Dedu (2004) {tmdb-7}.1080p.mkv", "video")
        write("Tabopi Dedu (2004) {tmdb-7}.1080p.srt", german)
        write("Tabopi Dedu (2004) {tmdb-7}.1080p.sdh.srt", german)
        write("Tabopi Dedu (2004) {tmdb-7}.1080p.en.srt", german)
        write("Kapodo (1999) {tmdb-8}.srt", "too short")
        write("Kolu (2001) {tmdb-9}.srt", german)
        write("Kolu (2001) {tmdb-9}.de.srt", "mine")
        val before = folder.list()!!.toSet()
        fun run(isTestRun: Boolean) = contentRenamer.processFilesFromDirectory(library.path, isTestRun = isTestRun, basePath = library.path)

        val preview = run(isTestRun = true)
        assertThat(folder.list()!!.toSet()).isEqualTo(before)
        assertThat(preview.moves.map { it.target.name })
            .containsExactlyInAnyOrder("Tabopi Dedu (2004) {tmdb-7}.1080p.de.srt", "Tabopi Dedu (2004) {tmdb-7}.1080p.de.sdh.srt")
        assertThat(preview.collisions.map { it.target.name }).containsExactly("Kolu (2001) {tmdb-9}.de.srt")

        assertThat(run(isTestRun = false).moves).hasSize(2)
        assertThat(folder.list()!!.toList()).contains("Tabopi Dedu (2004) {tmdb-7}.1080p.de.srt", "Tabopi Dedu (2004) {tmdb-7}.1080p.en.srt", "Kapodo (1999) {tmdb-8}.srt", "Kolu (2001) {tmdb-9}.srt")
        assertThat(File(folder, "Kolu (2001) {tmdb-9}.de.srt")).hasContent("mine")
        assertThat(run(isTestRun = false).moves).isEmpty()
        // nothing was looked up
        io.mockk.verify(exactly = 0) { mediaProxyService.search(any(), any<MediaType>()); mediaProxyService.findByRemoteMediaId(any(), any(), any()) }
    }

    @Test
    fun shouldNameEpisodesWithoutTheYearOfTheShowFolder(@TempDir library: File) {
        val show = MediaItem("Bogabo (2021)", year = 2021, type = MediaType.Series, id = "{tvdb-2}")
        val folder = "Series-Shows/B/Bogabo (2021) {tvdb-2}/Season 2"
        // a download is named by the title of the show, the rename run by the name of the file
        listOf("Bogabo (2021)", "Bogabo").forEach { title ->
            assertThat(LibraryPaths.getTargetFile(File("Bogabo.2021.S02E05.1080p.mkv"), show, title, 2, 5, "lib"))
                .isEqualTo("lib/$folder/Bogabo.S02E05.1080p.mkv")
        }
        assertThat(LibraryPaths.withoutYearOfShow("Bogabo (2005)", "Bogabo (2021)")).isEqualTo("Bogabo (2005)")
        assertThat(LibraryPaths.withoutYearOfShow("Bogabo (2021)", "Bogabo")).isEqualTo("Bogabo (2021)")
        assertThat(LibraryPaths.withoutYearOfShow("(2021)", "(2021)")).isEqualTo("(2021)")

        // the files named with the year before are renamed when the renamed files are checked again
        io.mockk.every { mediaProxyService.findByRemoteMediaId("{tvdb-2}", any(), any()) } returns show
        val file = File(library, "$folder/Bogabo (2021).S02E05.1080p.h264.mkv").apply { parentFile.mkdirs(); writeText("video") }
        val result = contentRenamer.processFilesFromDirectory(library.path, isTestRun = true, basePath = library.path, skipFilesWithRemoteId = false)
        assertThat(result.moves.single()).isEqualTo(ContentRenamer.Move(file, File(file.parentFile, "Bogabo.S02E05.1080p.h264.mkv")))
    }
}

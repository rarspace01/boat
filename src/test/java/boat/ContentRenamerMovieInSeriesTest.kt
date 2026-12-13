package boat

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import boat.rename.ContentRenamer
import boat.rename.LibraryFolders
import boat.rename.LibraryPaths
import boat.rename.MovieNameParser

class ContentRenamerMovieInSeriesTest {

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    @Test
    fun detectMoviesInSeriesFolders() {
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/N/Nikulo/Nikulo Complete Collection/3.Nikulo Movies/1 - Noget Cakez in the Lufu of Seme.mkv"))).isTrue()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/A/ASUG FABE (1991-1995) - Complete Animated TV Series and 2005 Movie - 720p x264/Movie (2005)/Asug Fabe - The Movie (2005 - 720p BluRay).mp4"))).isTrue()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/T/Tatene/Tatene/Tatene Movie Badlands Rumble [B529030E].mkv"))).isTrue()

        // packs of episodes and movies don't make their episodes movies
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/E/Ecuf of the Edaz/Ecuf of the Edaz 1-11+Movie 1-2 Complete (BDRip 1080p AC3 10bit) [HEVC] Dual Audio/Ecuf of the Edaz 10 Who Killed Azilo Takizawa (BDRip 1080p AC3 10bit).mkv"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/H/Hbupet.Qdatu.(2019-2020).1.S01.And.Babid.Of.Puvi.Movie.Web264/Season 1 (2019-20)/Hbupet Qdatu - S01 E01 - Tov Dapir Do Us Popo (1080p - DCU Web-DL).mp4"))).isFalse()
        // film versions of episodes, seasons, OVAs, extras and shows already in the library
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/A/The Apuziperot of Ybuku Izocifo Jcika/The Apuziperot of Ybuku Izocifo Jcika Film Versions 01 My First Adventure.avi"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/W/Wgolicaraba.(2021).Movie/WgoliCaraba.(2021).Movie.Season1.1080p.H264.AAC.2.0-IceJackal.mp4"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/R/Ruvem/Ruvem Movies & OVA/Ruvem - OVA 01.mkv"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/B/Bigade.Cenu.Sote.(2015)/Featurettes/Season 6/Training Videos/Movie Magic.mkv"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/O/The Osugol (US) {tvdb-73244}/Season 7/Tipici Lozuk Macatadu The Movie.mkv"))).isFalse()
        assertThat(LibraryFolders.isMovieInSeriesFolder(File("~/Series-Shows/F/Fotidik/Fotidik Complete Series/00 Fotidik Sazisoba - Pilot Film 2002 Eng Subs 1080p [H264-mp4].mp4"))).isFalse()
    }

    @Test
    fun extractMovieTitlesWithoutTheirNumbering() {
        fun nameAndYear(path: String) = MovieNameParser.extractMovieInSeriesNameAndYear(File(path))

        assertThat(nameAndYear("~/Series-Shows/R/Ruvem/Ruvem Movies & OVA/Ruvem?.[1992].-.Movie.02.-.Nubuc.My.Cebidagen.[1080p.BluRay.x264].[Jd].[DHD].mkv"))
            .isEqualTo(Pair("Ruvem Nubuc My Cebidagen", 1992))
        assertThat(nameAndYear("~/Series-Shows/H/Hcates no Kes/Movies/[Samir755] Hcates no Kes - Movie 2006 - The Lazeru of Ruri Death in Love.mkv"))
            .isEqualTo(Pair("Hcates no Kes The Lazeru of Ruri Death in Love", 2006))
        assertThat(nameAndYear("~/Series-Shows/N/Nikulo/Nikulo Complete Collection/3.Nikulo Movies/1 - Noget Cakez in the Lufu of Seme.mkv"))
            .isEqualTo(Pair("Noget Cakez in the Lufu of Seme", null))
        assertThat(nameAndYear("~/Series-Shows/K/KAD PELAFEDO (2002-2019) - Complete TV Series/g. LIVE-Action Film (2019)/Kad Pelafedo - The Movie (2019 - 1080p AMZN Web-DL).mp4"))
            .isEqualTo(Pair("Kad Pelafedo", 2019))
        assertThat(nameAndYear("~/Series-Shows/D/DOSO (1991-1999) - Complete Animated TV Series/Movie (1999)/DOGOm 1st Movie (1999 - 480p Web-DL).mp4"))
            .isEqualTo(Pair("DOGOm 1st Movie", 1999))
        assertThat(nameAndYear("~/Series-Shows/I/I Seb - 1965 to 1967 (Complete TV series in MP4 format)/I Seb - Movie - 2002 (Eluge Mopezu - Obuz Wkevus).mp4"))
            .isEqualTo(Pair("I Seb", 2002))
    }

    @Test
    fun titlesDontMakeHiddenFiles() {
        val hack = MediaItem(".hack//G.U. Trilogy", year = 2007, type = MediaType.Movie, id = "{tmdb-26595}")
        assertThat(LibraryPaths.getTargetFile(File("[GAX]dot_hack-G.U._Trilogy_-_Movie(ger.sub)(h264)[525944DF].mkv"), hack, "", null, null, "/Library"))
            .isEqualTo("/Library/Movies/H/hack G.U. Trilogy (2007) {tmdb-26595}.h264.mkv")
    }

    @Test
    fun moveMoviesFromSeriesFoldersToTheMovies(@TempDir tempDir: File) {
        val show = File(tempDir, "Series-Shows/B/BOGABO The Atavibik Sasase (1992-1999) - COMPLETE Season 1-6 and 2 Movies")
        val movies = File(show, "Movies (1993-98)").apply { mkdirs() }
        val theatrical = File(movies, "Bogabo - Mask of The Pupilemo, Theatrical Version (1993 - 1080p BluRay).mp4").apply { writeText("theatrical") }
        val openMatte = File(movies, "Bogabo - Mask of The Pupilemo, Open Matte Version (1993 - 1080p BluRay).mp4").apply { writeText("open matte") }
        val episode = File(File(show, "Season 1").apply { mkdirs() }, "Bogabo The Atavibik Sasase - S01E01 - On Lugireb Wnapu.mp4").apply { writeText("episode") }

        val pupilemo = MediaItem("Bogabo: Mask of the Pupilemo", year = 1993, type = MediaType.Movie, id = "{tmdb-14919}")
        val series = MediaItem("Bogabo: The Atavibik Sasase", year = 1992, type = MediaType.Series, id = "{tvdb-76168}")
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Series) } returns listOf(series)
        every { mediaProxyService.search(any(), MediaType.Series) } returns listOf(series)

        val library = File(tempDir, "Library").absolutePath
        contentRenamer.processFilesFromDirectory(File(tempDir, "Series-Shows").absolutePath, isTestRun = false, basePath = library)

        // the episode stays a series, one edition of the movie is moved, the other one is kept next to it as a ".dup1" file
        assertThat(File(library, "Series-Shows/B/Bogabo The Atavibik Sasase {tvdb-76168}/Season 1")).isDirectory()
        assertThat(episode).doesNotExist()
        val movieFile = File(library, "Movies/B/Bogabo Mask of the Pupilemo (1993) {tmdb-14919}.1080p.mp4")
        assertThat(movieFile).exists()
        assertThat(File(library, "Movies/B/Bogabo Mask of the Pupilemo (1993) {tmdb-14919}.1080p.dup1.mp4")).exists()
        assertThat(listOf(theatrical, openMatte).count { it.exists() }).isEqualTo(0)
        assertThat(movieFile.readText()).isIn("theatrical", "open matte")
    }

    @Test
    fun usesTheLookedUpYearWhenThePathHasNone(@TempDir tempDir: File) {
        val show = File(tempDir, "Series-Shows/M/Mudeto").apply { mkdirs() }
        File(show, "Mudeto - S01E01 - Pilot.mkv").apply { writeText("episode") }
        val series = MediaItem("Mudeto", year = 1996, type = MediaType.Series, id = "{tvdb-76111}")
        every { mediaProxyService.search(any(), MediaType.Series) } returns listOf(series)
        val log = File(tempDir, "rename.log")

        contentRenamer.processFilesFromDirectory(
            File(tempDir, "Series-Shows").absolutePath, log, isTestRun = true, basePath = File(tempDir, "Library").absolutePath
        )

        // the file name carries no year, so the year of the looked up show is logged
        assertThat(log.readText()).contains("Y: 1996")
    }

    @Test
    fun keepsTheMarkerWhileTheNameIsTakenAndDropsItAfterwards(@TempDir tempDir: File) {
        val pupilemo = MediaItem("Pupilemo", year = 1993, type = MediaType.Movie, id = "{tmdb-14919}")
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns pupilemo
        val library = File(tempDir, "Library")
        val folder = File(library, "Movies/P").apply { mkdirs() }
        val plain = File(folder, "Pupilemo (1993) {tmdb-14919}.1080p.mkv").apply { writeText("plain") }
        val marked = File(folder, "Pupilemo (1993) {tmdb-14919}.1080p.dup1.mkv").apply { writeText("marked") }

        contentRenamer.processFilesFromDirectory(File(library, "Movies").path, isTestRun = false, basePath = library.path, skipFilesWithRemoteId = false)
        assertThat(plain).exists()
        assertThat(marked).exists()

        plain.delete()
        contentRenamer.processFilesFromDirectory(File(library, "Movies").path, isTestRun = false, basePath = library.path, skipFilesWithRemoteId = false)
        assertThat(marked).doesNotExist()
        assertThat(plain.readText()).isEqualTo("marked")
    }

    @Test
    fun marksSubtitlesLikeTheirVideoAndLeavesThoseWithoutLanguageAsCollision(@TempDir tempDir: File) {
        val pupilemo = MediaItem("Pupilemo", year = 1993, type = MediaType.Movie, id = "{tmdb-14919}")
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), MediaType.Movie) } returns listOf(pupilemo)
        val library = File(tempDir, "Library")
        val libraryFolder = File(library, "Movies/P").apply { mkdirs() }
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.mkv").writeText("library")
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.en.srt").writeText("library")
        File(libraryFolder, "Pupilemo (1993) 1080p.srt").writeText("library")
        val incoming = File(tempDir, "Movies/Pupilemo (1993)").apply { mkdirs() }
        File(incoming, "Pupilemo (1993) 1080p.mkv").writeText("incoming")
        File(incoming, "Pupilemo (1993) 1080p.en.srt").writeText("incoming")
        File(incoming, "Pupilemo (1993) 1080p.srt").writeText("incoming")

        val result = contentRenamer.processFilesFromDirectory(File(tempDir, "Movies").path, isTestRun = false, basePath = library.path)

        assertThat(libraryFolder.list()).contains(
            "Pupilemo (1993) {tmdb-14919}.1080p.dup1.mkv", "Pupilemo (1993) {tmdb-14919}.1080p.dup1.en.srt"
        )
        // a subtitle without language keeps its name, which is taken: it is reported
        assertThat(result.collisions.map { it.source.name }).containsExactly("Pupilemo (1993) 1080p.srt")
    }

    @Test
    fun marksASubtitleWithTheNumberOfItsVideoNotTheFirstFreeOne(@TempDir tempDir: File) {
        val pupilemo = MediaItem("Pupilemo", year = 1993, type = MediaType.Movie, id = "{tmdb-14919}")
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), MediaType.Movie) } returns listOf(pupilemo)
        val library = File(tempDir, "Library")
        val libraryFolder = File(library, "Movies/P").apply { mkdirs() }
        // the marked copy has no subtitle, its number is free for subtitles but not the one of the new video
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.mkv").writeText("library")
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.dup1.mkv").writeText("library copy")
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.en.srt").writeText("library")
        val incoming = File(tempDir, "Movies/Pupilemo (1993)").apply { mkdirs() }
        // the subtitle sorts before its video
        File(incoming, "Pupilemo (1993) 1080p.en.srt").writeText("incoming")
        File(incoming, "Pupilemo (1993) 1080p.mkv").writeText("incoming")

        contentRenamer.processFilesFromDirectory(File(tempDir, "Movies").path, isTestRun = false, basePath = library.path)

        assertThat(File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.dup2.mkv").readText()).isEqualTo("incoming")
        assertThat(File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.dup2.en.srt").readText()).isEqualTo("incoming")
        assertThat(File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.dup1.en.srt")).doesNotExist()
    }

    @Test
    fun leavesASubtitleWhoseVideoKeptThePlainNameAsCollision(@TempDir tempDir: File) {
        val pupilemo = MediaItem("Pupilemo", year = 1993, type = MediaType.Movie, id = "{tmdb-14919}")
        every { mediaProxyService.search(any(), any<Int>(), MediaType.Movie) } returns listOf(pupilemo)
        every { mediaProxyService.search(any(), MediaType.Movie) } returns listOf(pupilemo)
        val library = File(tempDir, "Library")
        val libraryFolder = File(library, "Movies/P").apply { mkdirs() }
        // a subtitle left behind without its video takes the name
        File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.en.srt").writeText("library")
        val incoming = File(tempDir, "Movies/Pupilemo (1993)").apply { mkdirs() }
        File(incoming, "Pupilemo (1993) 1080p.mkv").writeText("incoming")
        File(incoming, "Pupilemo (1993) 1080p.en.srt").writeText("incoming")

        val result = contentRenamer.processFilesFromDirectory(File(tempDir, "Movies").path, isTestRun = false, basePath = library.path)

        assertThat(File(libraryFolder, "Pupilemo (1993) {tmdb-14919}.1080p.mkv").readText()).isEqualTo("incoming")
        // a ".dup1" subtitle would belong to no video
        assertThat(result.collisions.map { it.source.name }).containsExactly("Pupilemo (1993) 1080p.en.srt")
        assertThat(libraryFolder.list()).doesNotContain("Pupilemo (1993) {tmdb-14919}.1080p.dup1.en.srt")
    }
}

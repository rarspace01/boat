package boat.library

import boat.releases.TorrentType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class LibraryIndexExistingFilesTest {

    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private lateinit var libraryIndex: LibraryIndex

    private val existingMovies = listOf(
        "Italian.Job.2003.1080p.mkv",
        "Htizik.2007.720p.mkv",
        "It.2017.1080p.mkv",
        "Ivakisaka {tmdb-27205}.mkv",
        "Im Sitak Hzec {tmdb-1}.mkv",
        "Igi Suri Menopul {tmdb-2}.mkv",
    )

    @BeforeEach
    fun setUp() {
        every { cloudFileService.getFilesInPath(any()) } returns emptyList()
        libraryIndex = LibraryIndex(cloudFileService)
        val moviesPath = libraryIndex.letterFolderOf("I", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns existingMovies.map { moviesPath + it }
    }

    @Test
    fun shouldFindNoFilesForEmptySearch() {
        assertThat(libraryIndex.findExistingFiles(listOf(""))).isEmpty()
        assertThat(libraryIndex.findExistingFiles(listOf("   "))).isEmpty()
    }

    @Test
    fun shouldMatchWholeWordsOnly() {
        assertThat(libraryIndex.findExistingFiles(listOf("It"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("It 2017"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Job"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Itali"))).isEmpty()
    }

    @Test
    fun shouldMatchCaseInsensitive() {
        assertThat(libraryIndex.findExistingFiles(listOf("italian JOB"))).hasSize(1)
    }

    @Test
    fun shouldFindTitlesWithApostropheWithoutOneInTheLibrary() {
        assertThat(libraryIndex.findExistingFiles(listOf("I'm Sitak Hzec"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Im Sitak Hzec"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Igi Suri Menopul"))).hasSize(1)
    }

    @Test
    fun shouldFindAccentedAndLigatureTitlesWithoutAccents() {
        val moviesPath = libraryIndex.letterFolderOf("A", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(
            moviesPath + "Æon Flux (2005) {tmdb-1}.mkv",
            moviesPath + "École (2010) {tmdb-2}.mkv",
        )

        assertThat(libraryIndex.findExistingFiles(listOf("Aeon Flux"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Æon Flux"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Ecole"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("école"))).hasSize(1)
    }

    @Test
    fun shouldFindFilesWithApostropheForASearchWithout() {
        val moviesPath = libraryIndex.letterFolderOf("D", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Doce Levu Up {tmdb-3}.mkv")

        val found = libraryIndex.findExistingFiles(listOf("Doce Levu Up"))

        assertThat(found).hasSize(1)
        assertThat(found.single()).contains("Doce Levu Up")
    }

    @Test
    fun shouldMatchRemoteMediaId() {
        assertThat(libraryIndex.findExistingFiles(listOf("{tmdb-27205}"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("{tmdb-2720}"))).isEmpty()
    }

    @Test
    fun shouldListTheFilesBeforeTheFirstRefresh() {
        assertThat(libraryIndex.findExistingFiles(listOf("It"))).hasSize(1)
    }

    @Test
    fun shouldFindTheFilesOfAnyNameOnce() {
        assertThat(libraryIndex.findExistingFiles(listOf("Ivakisaka", "{tmdb-27205}", "{tmdb-1}"))).hasSize(2)
    }

    @Test
    fun shouldSearchTheNewListingOnceAFolderWasListedAgain() {
        val moviesPath = libraryIndex.letterFolderOf("O", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv")
        assertThat(libraryIndex.findExistingFiles(listOf("Opave"))).hasSize(1)
        assertThat(libraryIndex.findExistingFiles(listOf("Opave's Etifan"))).isEmpty()

        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv", moviesPath + "Opaves Etifan.2012.mkv")
        libraryIndex.refresh(listOf(moviesPath))

        assertThat(libraryIndex.findExistingFiles(listOf("Opave's Etifan")).single()).endsWith("/Movies/O/Opaves Etifan.2012.mkv")
    }

    @Test
    fun shouldCheckAQueuedEpisodeForTheEpisodeNotForTheSeries() {
        val seriesPath = libraryIndex.letterFolderOf("D", TorrentType.SERIES_SHOWS)
        every { cloudFileService.getFilesInPath(seriesPath) } returns listOf(
            "Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv",
            "Dobi {tvdb-1}/Season 1/Dobi.S01E02-E03.mkv",
            "Dobi {tvdb-1}/Dobi.S02E01.mkv",
        ).map { seriesPath + it }

        fun episode(season: Int, episode: Int?) = libraryIndex.findExistingFilesOf("Dobi", "{tvdb-1}", season, episode)

        assertThat(episode(1, 1)).hasSize(1)
        assertThat(episode(1, 3)).hasSize(1)
        assertThat(episode(1, 4)).isEmpty()
        assertThat(episode(2, 1)).hasSize(1)
        assertThat(episode(2, 2)).isEmpty()
        assertThat(episode(1, null)).hasSize(2)
        assertThat(episode(3, null)).isEmpty()
    }
}

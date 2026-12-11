package boat.info

import boat.torrent.TorrentType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class CloudServiceExistingFilesTest {

    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private lateinit var cloudService: CloudService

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
        cloudService = CloudService(cloudFileService)
        val moviesPath = cloudService.buildDestinationPathWithTypeOfMediaWithoutSubFolders("I", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns existingMovies.map { moviesPath + it }
        every { cloudFileService.isCacheFilled } returns true
    }

    @Test
    fun shouldFindNoFilesForEmptySearch() {
        assertThat(cloudService.findExistingFiles(listOf(""))).isEmpty()
        assertThat(cloudService.findExistingFiles(listOf("   "))).isEmpty()
    }

    @Test
    fun shouldMatchWholeWordsOnly() {
        assertThat(cloudService.findExistingFiles(listOf("It"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("It 2017"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Job"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Itali"))).isEmpty()
    }

    @Test
    fun shouldMatchCaseInsensitive() {
        assertThat(cloudService.findExistingFiles(listOf("italian JOB"))).hasSize(1)
    }

    @Test
    fun shouldFindTitlesWithApostropheWithoutOneInTheLibrary() {
        assertThat(cloudService.findExistingFiles(listOf("I'm Sitak Hzec"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Im Sitak Hzec"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Igi Suri Menopul"))).hasSize(1)
    }

    @Test
    fun shouldFindAccentedAndLigatureTitlesWithoutAccents() {
        val moviesPath = cloudService.buildDestinationPathWithTypeOfMediaWithoutSubFolders("A", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(
            moviesPath + "Æon Flux (2005) {tmdb-1}.mkv",
            moviesPath + "École (2010) {tmdb-2}.mkv",
        )

        assertThat(cloudService.findExistingFiles(listOf("Aeon Flux"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Æon Flux"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Ecole"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("école"))).hasSize(1)
    }

    @Test
    fun shouldFindFilesWithApostropheForASearchWithout() {
        val moviesPath = cloudService.buildDestinationPathWithTypeOfMediaWithoutSubFolders("D", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Doce Levu Up {tmdb-3}.mkv")

        val found = cloudService.findExistingFiles(listOf("Doce Levu Up"))

        assertThat(found).hasSize(1)
        assertThat(found.single()).contains("Doce Levu Up")
    }

    @Test
    fun shouldMatchRemoteMediaId() {
        assertThat(cloudService.findExistingFiles(listOf("{tmdb-27205}"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("{tmdb-2720}"))).isEmpty()
    }

    @Test
    fun shouldListTheFilesIfCacheIsNotFilledYet() {
        every { cloudFileService.isCacheFilled } returns false
        assertThat(cloudService.findExistingFiles(listOf("It"))).hasSize(1)
    }

    @Test
    fun shouldFindTheFilesOfAnyNameOnce() {
        assertThat(cloudService.findExistingFiles(listOf("Ivakisaka", "{tmdb-27205}", "{tmdb-1}"))).hasSize(2)
    }

    @Test
    fun shouldSearchTheNewListingOnceAFolderWasListedAgain() {
        val moviesPath = cloudService.buildDestinationPathWithTypeOfMediaWithoutSubFolders("O", TorrentType.MOVIES)
        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv")
        assertThat(cloudService.findExistingFiles(listOf("Opave"))).hasSize(1)
        assertThat(cloudService.findExistingFiles(listOf("Opave's Etifan"))).isEmpty()

        every { cloudFileService.getFilesInPath(moviesPath) } returns listOf(moviesPath + "Opave.2010.mkv", moviesPath + "Opaves Etifan.2012.mkv")

        assertThat(cloudService.findExistingFiles(listOf("Opave's Etifan")).single()).endsWith("/Movies/O/Opaves Etifan.2012.mkv")
    }
}

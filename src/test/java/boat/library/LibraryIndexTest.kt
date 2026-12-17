package boat.library

import boat.core.BoatSettings
import boat.releases.TorrentType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

internal class LibraryIndexTest {

    private val cloudFileService: CloudFileService = mockk()
    private val index = LibraryIndex(cloudFileService, BoatSettings { if (it == BoatSettings.RCLONE_DIR) "remote:Library" else null })

    @Test
    fun shouldListAFolderOnceAndThenKeepItsListing() {
        every { cloudFileService.getFilesInPath("remote:Library/Movies/A/") } returns listOf("remote:Library/Movies/A/a.mkv")

        assertThat(index.listing("remote:Library/Movies/A/")).containsExactly("remote:Library/Movies/A/a.mkv")
        assertThat(index.listing("remote:Library/Movies/A/")).containsExactly("remote:Library/Movies/A/a.mkv")

        verify(exactly = 1) { cloudFileService.getFilesInPath("remote:Library/Movies/A/") }
    }

    @Test
    fun shouldKeepAnEmptyListingButTryAFailedOneAgain() {
        every { cloudFileService.getFilesInPath("remote:Library/Movies/A/") } returns emptyList()
        every { cloudFileService.getFilesInPath("remote:Library/Movies/B/") } returns null

        repeat(2) {
            assertThat(index.listing("remote:Library/Movies/A/")).isEmpty()
            assertThat(index.listing("remote:Library/Movies/B/")).isNull()
        }

        verify(exactly = 1) { cloudFileService.getFilesInPath("remote:Library/Movies/A/") }
        verify(exactly = 2) { cloudFileService.getFilesInPath("remote:Library/Movies/B/") }
    }

    @Test
    fun shouldListAForgottenFolderAgain() {
        every { cloudFileService.getFilesInPath("remote:Library/Movies/A/") } returns emptyList()
        index.listing("remote:Library/Movies/A/")

        index.forget("remote:Library/Movies/A/")
        index.listing("remote:Library/Movies/A/")

        verify(exactly = 2) { cloudFileService.getFilesInPath("remote:Library/Movies/A/") }
    }

    @Test
    fun shouldBuildTheLetterFoldersOfTheLibrary() {
        assertThat(index.letterFolders(listOf(TorrentType.MOVIES)))
            .hasSize(28)
            .startsWith("remote:Library/Movies/A/", "remote:Library/Movies/B/")
            .endsWith("remote:Library/Movies/?/", "remote:Library/Movies/0-9/")
        assertThat(index.letterFolderOf("the Opave 2010", TorrentType.SERIES_SHOWS)).isEqualTo("remote:Library/Series-Shows/O/")
    }

    @Test
    fun shouldFindTheLetterFolderOfAPathOfTheLibrary() {
        assertThat(index.letterFolderOfPath("remote:Library", "Movies/A/A Movie (2020)/a.mkv")).isEqualTo("remote:Library/Movies/A/")
        // a root of only the remote keeps the slash, like the letter folders are built
        assertThat(index.letterFolderOfPath("remote:", "Movies/A/a.mkv")).isEqualTo("remote:/Movies/A/")
        assertThat(index.letterFolderOfPath("remote:Library", "Movies/A")).isNull()
    }

    @Test
    fun shouldReplaceTheListingsWithoutForgettingThemFirst() {
        every { cloudFileService.getFilesInPath("remote:Movies/A/") } returnsMany listOf(listOf("old.mkv"), listOf("new.mkv"))
        every { cloudFileService.getFilesInPath("remote:Movies/B/") } returns listOf("b.mkv")
        index.listing("remote:Movies/A/")

        val listed = index.refresh(listOf("remote:Movies/A/", "remote:Movies/B/", "remote:Movies/A/"))

        assertThat(listed).isEqualTo(2)
        assertThat(index.listing("remote:Movies/A/")).containsExactly("new.mkv")
        assertThat(index.listing("remote:Movies/B/")).containsExactly("b.mkv")
        verify(exactly = 2) { cloudFileService.getFilesInPath("remote:Movies/A/") }
    }

    @Test
    fun shouldKeepTheLastListingOfAFolderWhichCantBeListed() {
        every { cloudFileService.getFilesInPath("remote:Movies/A/") } returnsMany listOf(listOf("a.mkv"), null)
        index.listing("remote:Movies/A/")

        assertThat(index.refresh(listOf("remote:Movies/A/"))).isZero
        assertThat(index.listing("remote:Movies/A/")).containsExactly("a.mkv")
    }

    @Test
    fun shouldListSeveralFoldersAtATime() {
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        every { cloudFileService.getFilesInPath(any()) } answers {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            Thread.sleep(200)
            running.decrementAndGet()
            emptyList()
        }

        index.refresh((1..8).map { "remote:Movies/$it/" })

        assertThat(mostAtOnce.get()).isEqualTo(boat.core.Workers.LIBRARY_LISTINGS)
    }

    @Test
    fun shouldRefreshTheFoldersOfTheLettersForAllTypes() {
        every { cloudFileService.getFilesInPath(any()) } returns emptyList()

        val listed = index.refreshLetters(listOf("A", "O", "A", " "))

        assertThat(listed).isEqualTo(2 * TorrentType.entries.size)
        verify { cloudFileService.getFilesInPath("remote:Library/Movies/A/") }
        verify { cloudFileService.getFilesInPath("remote:Library/Series-Shows/O/") }
    }

    @Test
    fun shouldStartWithoutARefresh() {
        assertThat(index.isFilled).isFalse()
        assertThat(index.lastRefresh).isNull()
        assertThat(index.refreshStartedAt).isNull()
    }

    @Test
    fun shouldRememberTheRefreshOfAllFolders() {
        every { cloudFileService.getFilesInPath(any()) } returns emptyList()
        every { cloudFileService.getFilesInPath("remote:Library/Movies/B/") } returns null

        val listed = index.refreshAll()

        val all = 28 * TorrentType.entries.size
        assertThat(listed).isEqualTo(all - 1)
        assertThat(index.isFilled).isTrue()
        assertThat(index.lastRefresh!!.folders).isEqualTo(all - 1)
        assertThat(index.refreshStartedAt).isNull()
    }

    @Test
    fun shouldShowARunningRefreshAndEndItEvenIfTheListingFails() {
        every { cloudFileService.getFilesInPath(any()) } answers {
            assertThat(index.refreshStartedAt).isNotNull()
            throw IllegalStateException("broken")
        }

        assertThatThrownBy { index.refreshAll() }.hasRootCauseMessage("broken")

        assertThat(index.refreshStartedAt).isNull()
        assertThat(index.isFilled).isFalse()
    }
}

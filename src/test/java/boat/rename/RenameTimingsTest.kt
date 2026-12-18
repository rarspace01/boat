package boat.rename

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Where the time of a rename run goes. */
internal class RenameTimingsTest {

    @TempDir
    lateinit var library: File

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    private fun file(path: String) = File(library, path).apply {
        parentFile.mkdirs()
        writeText(path)
    }

    @Test
    fun shouldTellTheTimeOfTheLookupsAndTheFoldersOfARun() {
        val show = MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}")
        every { mediaProxyService.search(any(), any<MediaType>()) } answers { Thread.sleep(20); listOf(show) }
        every { mediaProxyService.search(any(), any<Int>(), any()) } answers { Thread.sleep(20); listOf(show) }
        every { mediaProxyService.onlineSearches } returnsMany listOf(10, 12)
        file("Series-Shows/K/Kolu.Pabi.S01/Kolu.Pabi.S01E01.mkv")
        file("Series-Shows/K/Kolu.Pabi.S01/Kolu.Pabi.S01E02.mkv")
        file("Series-Shows/K/Kolu.Pabi.S01/Extras/readme.txt")

        val result = contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, basePath = library.path)

        val timings = result.timings
        assertThat(result.moves).hasSize(2)
        assertThat(timings.nanos(RenameTimings.Phase.LOOKUPS)).isGreaterThanOrEqualTo(40_000_000)
        // the lookups are not counted as reading the names
        assertThat(timings.nanos(RenameTimings.Phase.NAMES)).isLessThan(timings.nanos(RenameTimings.Phase.LOOKUPS))
        assertThat(timings.onlineSearches.get()).isEqualTo(2)
        assertThat(timings.slowestFolders.map { it.folder.name to it.files }).containsExactly("Kolu.Pabi.S01" to 2, "Extras" to 1)
        assertThat(timings.summary()).contains("lookups 0.", "(2 searches online)", "listing folders", "targets")
        assertThat(timings.slowestFoldersSummary(library).first()).startsWith("Series-Shows/K/Kolu.Pabi.S01 (2 files) ")
    }

    @Test
    fun shouldKeepTheSlowestFoldersOnly() {
        val timings = RenameTimings()

        (1..15).forEach { timings.folderDone(File("folder-$it"), it, it * 1_000_000_000L) }

        assertThat(timings.slowestFolders).hasSize(RenameTimings.SLOWEST_FOLDERS)
        assertThat(timings.slowestFolders.first().folder.name).isEqualTo("folder-15")
        assertThat(timings.slowestFoldersSummary(null).first()).isEqualTo("folder-15 (15 files) 15.0 s")
    }
}

package boat.services

import boat.ContentRenamer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class RenameRunServiceTest {

    @TempDir
    lateinit var library: File

    private val contentRenamer: ContentRenamer = mockk()
    private val service = RenameRunService(contentRenamer) { it.run() }

    private fun file(path: String) = File(library, path).apply {
        parentFile.mkdirs()
        writeText(path)
    }

    private fun preview(vararg moves: ContentRenamer.Move): RenameRunService.State.Previewed {
        File(library, "Movies").mkdirs()
        File(library, "Series-Shows").mkdirs()
        every { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any()) } returns ContentRenamer.RunResult()
        every { contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, null, true, library.path, true) } returns
                ContentRenamer.RunResult().apply { this.moves += moves }
        service.preview(library, checkRenamedFiles = false)
        return service.state as RenameRunService.State.Previewed
    }

    @Test
    fun shouldRenameTheSelectedFilesOnlyAndRemoveTheFoldersItEmptied() {
        val junk = file("Series-Shows/B/Bogabo {tmdb-1}/Season 1/}{serie}{ Bogabo.S01E01.avi")
        val cleaned = File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.avi")
        val download = file("Series-Shows/D/Dobi.S01.1080p/Dobi.S01E01.mkv")
        val notSelected = file("Series-Shows/C/Cike.S01E01.mkv")
        val preview = preview(
            ContentRenamer.Move(junk, cleaned),
            ContentRenamer.Move(download, File(library, "Series-Shows/D/Dobi {tmdb-2}/Season 1/Dobi.S01E01.1080p.mkv")),
            ContentRenamer.Move(notSelected, File(library, "Series-Shows/C/Cike {tmdb-3}/Season 1/Cike.S01E01.mkv")),
        )
        assertThat(junk).exists()
        var done: List<ContentRenamer.Move> = emptyList()

        assertThat(service.rename(preview.id, setOf(0, 1)) { done = it }).isTrue

        assertThat(junk).doesNotExist()
        assertThat(cleaned).exists()
        assertThat(File(library, "Series-Shows/D/Dobi {tmdb-2}/Season 1/Dobi.S01E01.1080p.mkv")).exists()
        assertThat(File(library, "Series-Shows/D/Dobi.S01.1080p")).doesNotExist()
        assertThat(notSelected).exists()
        assertThat(done).hasSize(2)
        // the letter folders stay even if they are empty
        assertThat(File(library, "Series-Shows/D")).isDirectory()
        assertThat((service.state as RenameRunService.State.Renamed).report).contains("MOVED", "REMOVED empty folder")
    }

    @Test
    fun shouldNotOverwriteATargetWhichExistsSinceThePreview() {
        val source = file("Series-Shows/B/Bogabo.S01E01.mkv")
        val target = File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")
        val preview = preview(ContentRenamer.Move(source, target))
        file("Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")

        service.rename(preview.id, setOf(0))

        assertThat(source).exists()
        assertThat(target.readText()).isEqualTo("Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")
        assertThat((service.state as RenameRunService.State.Renamed).report).contains("SKIPPED", "the target exists")
    }

    @Test
    fun shouldNotRenameForAnotherPreviewThanTheCurrentOne() {
        val source = file("Series-Shows/B/Bogabo.S01E01.mkv")
        val move = ContentRenamer.Move(source, File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv"))
        val old = preview(move)
        preview(move)

        assertThat(service.rename(old.id, setOf(0))).isFalse
        assertThat(source).exists()
    }
}

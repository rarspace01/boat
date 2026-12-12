package boat.services

import boat.rename.ContentRenamer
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
        every { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) } returns ContentRenamer.RunResult()
        every { contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, null, true, library.path, true, any()) } returns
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
    fun shouldRemoveTheTitleFolderItEmptiedButKeepTheLetterFolder() {
        val episode = file("Series-Shows/X/Bogabo.S01.1080p/Bogabo.S01E01.mkv")
        val preview = preview(ContentRenamer.Move(episode, File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")))

        service.rename(preview.id, setOf(0))

        assertThat(File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")).exists()
        assertThat(File(library, "Series-Shows/X/Bogabo.S01.1080p")).doesNotExist()
        assertThat(File(library, "Series-Shows/X")).isDirectory()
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
    fun shouldRenameAllFilesOfThePreview() {
        val first = file("Series-Shows/B/Bogabo.S01E01.mkv")
        val second = file("Series-Shows/C/Cike.S01E01.mkv")
        val preview = preview(
            ContentRenamer.Move(first, File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")),
            ContentRenamer.Move(second, File(library, "Series-Shows/C/Cike {tmdb-3}/Season 1/Cike.S01E01.mkv")),
        )
        var done: List<ContentRenamer.Move> = emptyList()

        assertThat(service.renameAll("another-preview")).isFalse
        assertThat(service.renameAll(preview.id) { done = it }).isTrue

        assertThat(first).doesNotExist()
        assertThat(second).doesNotExist()
        assertThat(File(library, "Series-Shows/B/Bogabo {tmdb-1}/Season 1/Bogabo.S01E01.mkv")).exists()
        assertThat(File(library, "Series-Shows/C/Cike {tmdb-3}/Season 1/Cike.S01E01.mkv")).exists()
        assertThat(done).hasSize(2)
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

    @Test
    fun shouldShowThePreviewWhileItIsIdentifyingTheFiles() {
        File(library, "Movies").mkdirs()
        val move = ContentRenamer.Move(File(library, "Movies/A/Arapef.2009.mkv"), File(library, "Movies/A/Arapef (2009) {tmdb-1}.mkv"))
        var seenWhileRunning: RenameRunService.State? = null
        every { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) } answers {
            val result = arg<ContentRenamer.RunResult>(5)
            result.moves += move
            seenWhileRunning = service.state
            result
        }

        service.preview(library, checkRenamedFiles = true)

        val running = seenWhileRunning as RenameRunService.State.Running
        val done = service.state as RenameRunService.State.Previewed
        assertThat(running.preview?.id).isEqualTo(done.id)
        assertThat(running.preview?.result?.moves).containsExactly(move)
        // the result the renamer filled is not added a second time
        assertThat(done.result.moves).containsExactly(move)
    }

    @Test
    fun shouldCheckTheTransferFolderOnlyIfAskedTo() {
        listOf("Movies", "Series-Shows", "transfer").forEach { File(library, it).mkdirs() }
        every { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) } returns ContentRenamer.RunResult()

        service.preview(library, checkRenamedFiles = false)
        io.mockk.verify(exactly = 0) { contentRenamer.processFilesFromDirectory(File(library, "transfer").path, any(), any(), any(), any(), any()) }
        assertThat((service.state as RenameRunService.State.Previewed).includedTransfer).isFalse

        service.preview(library, checkRenamedFiles = false, includeTransfer = true)
        io.mockk.verify { contentRenamer.processFilesFromDirectory(File(library, "transfer").path, null, true, library.path, true, any()) }
        assertThat((service.state as RenameRunService.State.Previewed).includedTransfer).isTrue
    }

    @Test
    fun shouldNotTakeTheTransferFolderAloneForALibrary() {
        File(library, "transfer").mkdirs()

        service.preview(library, checkRenamedFiles = false, includeTransfer = true)

        assertThat((service.state as RenameRunService.State.Failed).message).contains("no movies or series folder")
    }

    @Test
    fun shouldMoveADownloadOutOfTransferAndKeepTheLetterFolder() {
        val download = file("transfer/D/Dobi.S01.1080p/Dobi.S01E01.mkv")
        val target = File(library, "Series-Shows/D/Dobi {tvdb-2}/Season 1/Dobi.S01E01.1080p.mkv")
        val preview = preview(ContentRenamer.Move(download, target))

        service.rename(preview.id, setOf(0))

        assertThat(target).exists()
        assertThat(File(library, "transfer/D/Dobi.S01.1080p")).doesNotExist()
        assertThat(File(library, "transfer/D")).isDirectory()
    }
}

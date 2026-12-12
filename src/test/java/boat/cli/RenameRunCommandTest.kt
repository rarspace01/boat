package boat.cli

import boat.Application
import boat.rename.ContentRenamer
import boat.info.MediaProxyService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.DefaultApplicationArguments
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Duration

internal class RenameRunCommandTest {

    @TempDir
    lateinit var library: File

    private val mediaProxyService: MediaProxyService = mockk {
        every { cacheFileName } returns "mediaProxyCache"
        every { cachedEntries } returns 42
    }
    private val contentRenamer: ContentRenamer = mockk {
        every { mediaProxyService } returns this@RenameRunCommandTest.mediaProxyService
    }
    private val output = ByteArrayOutputStream()
    private val command = RenameRunCommand(contentRenamer).apply {
        out = PrintStream(output, true)
        pollMillis = 10
    }

    private fun file(path: String) = File(library, path).apply {
        parentFile.mkdirs()
        writeText(path)
    }

    /** The renamer fills the result of the run with [fill] for the folder [folder], nothing for the other folders. */
    private fun renamerFills(folder: String, fill: (ContentRenamer.RunResult) -> Unit) {
        every { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) } answers {
            val result = arg<ContentRenamer.RunResult>(5)
            if (firstArg<String>() == File(library, folder).path) fill(result)
            result
        }
    }

    @Test
    fun shouldRenameEverythingItFindsAndPrintTheProgress() {
        val episode = file("Series-Shows/D/Dobi.S01.1080p/Dobi.S01E01.mkv")
        val unknown = file("Series-Shows/X/Xuvo.mkv")
        file("Movies/T/Tadu (2001) {tmdb-5}/Tadu.mkv")
        val target = File(library, "Series-Shows/D/Dobi {tvdb-2}/Season 1/Dobi.S01E01.1080p.mkv")
        renamerFills("Series-Shows") { result ->
            result.filesChecked += 2
            result.moves += ContentRenamer.Move(episode, target)
            result.unidentified += unknown
        }

        val exitCode = command.run(library, checkRenamed = false, dryRun = false)

        assertThat(exitCode).isEqualTo(0)
        verify { contentRenamer.processFilesFromDirectory(File(library, "Movies").path, null, false, library.path, true, any()) }
        verify { contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, null, false, library.path, true, any()) }
        assertThat(output.toString())
            .contains("media cache: 42 entries from ")
            .contains("checking 3 files, files with a remote media id are skipped")
            .contains("[2/3] MOVED Series-Shows/D/Dobi.S01.1080p/Dobi.S01E01.mkv\n    -> Series-Shows/D/Dobi {tvdb-2}/Season 1/Dobi.S01E01.1080p.mkv")
            .contains("[2/3] NOTHING FOUND Series-Shows/X/Xuvo.mkv")
            .contains("2 files checked, 1 moved, 0 not moved as the target exists, 0 failed, nothing found for 1")
            .doesNotContain("dry run")
    }

    @Test
    fun shouldOnlyPrintWhatWouldMoveInADryRun() {
        val episode = file("Series-Shows/D/Dobi.S01E01.mkv")
        renamerFills("Series-Shows") { result ->
            result.filesChecked++
            result.moves += ContentRenamer.Move(episode, File(library, "Series-Shows/D/Dobi {tvdb-2}/Season 1/Dobi.S01E01.mkv"))
        }

        val exitCode = command.run(library, checkRenamed = true, dryRun = true)

        assertThat(exitCode).isEqualTo(0)
        verify { contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, null, true, library.path, false, any()) }
        assertThat(output.toString())
            .contains("dry run, nothing is moved: checking 1 files, the files with a remote media id as well")
            .contains("[1/1] WOULD MOVE Series-Shows/D/Dobi.S01E01.mkv")
            .contains("1 would be moved")
    }

    @Test
    fun shouldPrintWhereItIsWhileNothingHappens() {
        file("Series-Shows/B/Bogabo.S01E01.mkv")
        command.statusMillis = 0
        renamerFills("Series-Shows") { result ->
            result.currentFolder = File(library, "Series-Shows/B")
            result.filesChecked++
            Thread.sleep(200)
        }

        command.run(library, checkRenamed = false, dryRun = false)

        assertThat(output.toString()).containsPattern("\\[1/1] 0:00:0\\d elapsed, checking Series-Shows/B")
    }

    @Test
    fun shouldFailIfAMoveFailed() {
        val episode = file("Series-Shows/D/Dobi.S01E01.mkv")
        renamerFills("Series-Shows") { result ->
            result.failed += ContentRenamer.Move(episode, File(library, "Series-Shows/D/Dobi {tvdb-2}/Season 1/Dobi.S01E01.mkv"))
        }

        assertThat(command.run(library, checkRenamed = false, dryRun = false)).isEqualTo(RenameRunCommand.FAILED)
        assertThat(output.toString()).contains("FAILED Series-Shows/D/Dobi.S01E01.mkv", "1 failed")
    }

    @Test
    fun shouldFailIfTheRunFailed() {
        file("Series-Shows/D/Dobi.S01E01.mkv")
        renamerFills("Series-Shows") { throw IllegalStateException("the mount is gone") }

        assertThat(command.run(library, checkRenamed = false, dryRun = false)).isEqualTo(RenameRunCommand.FAILED)
        assertThat(output.toString()).contains("the rename run failed: the mount is gone")
    }

    @Test
    fun shouldTellThatTheMediaCacheIsEmpty() {
        file("Series-Shows/D/Dobi.S01E01.mkv")
        every { mediaProxyService.cachedEntries } returns 0
        renamerFills("Series-Shows") {}

        command.run(library, checkRenamed = false, dryRun = false)

        assertThat(output.toString()).contains("the media cache is empty")
    }

    @Test
    fun shouldNotRunWithoutAMoviesOrSeriesFolder() {
        File(library, "Other").mkdirs()

        assertThat(command.run(library, checkRenamed = false, dryRun = false)).isEqualTo(RenameRunCommand.USAGE_ERROR)
        verify(exactly = 0) { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun shouldTakeTheOptionsFromTheCommandLine() {
        file("Series-Shows/D/Dobi.S01E01.mkv")
        renamerFills("Series-Shows") {}

        command.run(DefaultApplicationArguments("--rename-run=${library.path}", "--check-renamed", "--dry-run"))

        assertThat(command.exitCode).isEqualTo(0)
        verify { contentRenamer.processFilesFromDirectory(File(library, "Series-Shows").path, null, true, library.path, false, any()) }
    }

    @Test
    fun shouldShowTheUsageWithoutALibrary() {
        command.run(DefaultApplicationArguments("--rename-run"))

        assertThat(command.exitCode).isEqualTo(RenameRunCommand.USAGE_ERROR)
        assertThat(output.toString()).contains("usage: java -jar boat.jar --rename-run=<library folder>")
    }

    @Test
    fun shouldDoNothingWhenTheServerStarts() {
        command.run(DefaultApplicationArguments())

        assertThat(command.exitCode).isEqualTo(0)
        assertThat(output.toString()).isEmpty()
        verify(exactly = 0) { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun shouldTellIfTheRenameRunIsRequested() {
        assertThat(RenameRunCommand.isRequested(arrayOf("--rename-run=~/Series-Shows-root"))).isTrue
        assertThat(RenameRunCommand.isRequested(arrayOf("--rename-run"))).isTrue
        assertThat(RenameRunCommand.isRequested(arrayOf("--rename-runner=x", "--server.port=8081"))).isFalse
    }

    @Test
    fun shouldExpandTheHomeFolder() {
        val home = System.getProperty("user.home")
        assertThat(RenameRunCommand.expandHome("~/media")).isEqualTo(File("$home/media"))
        assertThat(RenameRunCommand.expandHome("/mnt/media")).isEqualTo(File("/mnt/media"))
    }

    @Test
    fun shouldFormatTheElapsedTime() {
        assertThat(RenameRunCommand.format(Duration.ofSeconds(3725))).isEqualTo("1:02:05")
    }

    @Test
    fun shouldStartWithoutSchedulingAndKeepTheSettingsGivenOnTheCommandLine() {
        val args = Application.renameRunArgs(arrayOf("--rename-run=/mnt/media", "--logging.threshold.console=INFO"))

        assertThat(args).containsExactly(
            "--boat.scheduling.enabled=false", "--logging.file.name=boat-rename-run.log", "--rename-run=/mnt/media", "--logging.threshold.console=INFO"
        )
    }

    @Test
    fun shouldCheckTheTransferFolderOnlyIfAskedTo() {
        file("Series-Shows/D/Dobi.S01E01.mkv")
        file("transfer/E/Elomi.S01E01.mkv")
        renamerFills("transfer") {}

        command.run(DefaultApplicationArguments("--rename-run=${library.path}", "--dry-run"))
        verify(exactly = 0) { contentRenamer.processFilesFromDirectory(File(library, "transfer").path, any(), any(), any(), any(), any()) }

        command.run(DefaultApplicationArguments("--rename-run=${library.path}", "--include-transfer", "--dry-run"))
        verify { contentRenamer.processFilesFromDirectory(File(library, "transfer").path, null, true, library.path, true, any()) }
        assertThat(output.toString()).contains("checking 2 files")
    }

    @Test
    fun shouldNotTakeTheTransferFolderAloneForALibrary() {
        file("transfer/E/Elomi.S01E01.mkv")

        assertThat(command.run(library, checkRenamed = false, dryRun = true, includeTransfer = true)).isEqualTo(RenameRunCommand.USAGE_ERROR)
        verify(exactly = 0) { contentRenamer.processFilesFromDirectory(any(), any(), any(), any(), any(), any()) }
    }
}

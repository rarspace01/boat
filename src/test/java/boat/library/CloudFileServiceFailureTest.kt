package boat.library

import boat.expectedErrors
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/** The answers of rclone the listings, deletions and moves have to cope with: failures, odd output, no rclone at all. */
internal class CloudFileServiceFailureTest {

    @TempDir
    lateinit var tempDir: Path

    private val dir: File get() = tempDir.toFile()

    private fun service(script: String) = CloudFileService(RcloneClient(
        File(dir, "rclone-${script.hashCode()}").apply {
            writeText("#!/bin/sh\n$script\n")
            setExecutable(true)
        }.path
    ))

    private val noRclone get() = CloudFileService(RcloneClient(File(dir, "no-rclone").path))

    private val failing = """echo "ERROR : couldn't connect" >&2; exit 1"""

    @Test
    fun `should list the files below a remote folder`() {
        assertThat(service("""echo '[{"Path":"b/x.mkv"},{"Path":"A/y.mkv"}]'""").listFilesRecursively("remote:Library"))
            .containsExactly("A/y.mkv", "b/x.mkv")
        assertThat(service(failing).listFilesRecursively("remote:Library")).isNull()
        assertThat(service("echo '{}'").listFilesRecursively("remote:Library")).isNull()
        assertThat(service("echo 'not json {'").listFilesRecursively("remote:Library")).isNull()
        assertThat(noRclone.listFilesRecursively("remote:Library")).isNull()
    }

    @Test
    fun `should not keep a listing of a letter folder which rclone could only read in part`() {
        val partial = """echo '[{"Path":"A Movie/a.mkv"}]'; echo "ERROR : B Movie: error listing: couldn't list directory" >&2; exit 3"""
        val missing = """echo '[]'; echo "ERROR : : error listing: directory not found" >&2; exit 3"""

        assertThat(service(partial).getFilesInPath("remote:Library/Movies/A/")).isNull()
        assertThat(service(missing).getFilesInPath("remote:Library/Movies/A/")).isEmpty()
        assertThat(service("""echo '[{"Path":"a.mkv"}]'""").getFilesInPath("remote:Library/Movies/A/")).containsExactly("remote:Library/Movies/A/a.mkv")
    }

    @Test
    fun `should not list the files with their size if rclone fails`() {
        assertThat(service(failing).listFilesWithSizeRecursively("remote:Library")).isNull()
        assertThat(service("echo '{}'").listFilesWithSizeRecursively("remote:Library")).isNull()
        assertThat(noRclone.listFilesWithSizeRecursively("remote:Library")).isNull()
        assertThat(service("""echo '[{"Path":"a.mkv"}]'""").listFilesWithSizeRecursively("remote:Library"))
            .containsExactly(CloudFileService.RemoteFile("a.mkv", -1))
    }

    @Test
    fun `should not list the folders if rclone fails`() {
        assertThat(service(failing).listDirectoriesRecursively("remote:Library")).isNull()
        assertThat(service("echo '{}'").listDirectoriesRecursively("remote:Library")).isNull()
        assertThat(noRclone.listDirectoriesRecursively("remote:Library")).isNull()
    }

    @Test
    fun `should not list a folder directly if rclone gives no list`() {
        assertThat(service("echo '{}'").listDirectory("remote:Library")).isNull()
        assertThat(noRclone.listDirectory("remote:Library")).isNull()
        assertThat(service("""echo '[{"Path":"a.mkv"},1]'""").listDirectory("remote:Library"))
            .containsExactly(CloudFileService.RemoteEntry("a.mkv", false, -1, null))
    }

    @Test
    fun `should tell why a deletion failed`() {
        assertThat(service("exit 2").deleteEmptyDirectory("remote:Library/A")).isEqualTo("rclone failed with exit code 2")
        assertThat(service("exit 2").deleteFile("remote:Library/a.mkv")).isEqualTo("rclone failed with exit code 2")
        assertThat(service("exit 2").deleteDirectory("remote:Library/A")).isEqualTo("rclone failed with exit code 2")
        assertThat(noRclone.deleteDirectory("remote:Library/A")).isNotBlank()
        assertThat(noRclone.deleteEmptyDirectory("remote:Library/A")).isNotBlank()
        assertThat(noRclone.deleteFile("remote:Library/a.mkv")).isNotBlank()
    }

    @Test
    fun `should tell if a file exists`() {
        assertThat(service("""echo '{"Path":"a.mkv"}'""").exists("remote:Library/a.mkv")).isTrue()
        assertThat(service("exit 3").exists("remote:Library/a.mkv")).isFalse()
        assertThat(service("exit 4").exists("remote:Library/a.mkv")).isFalse()
        assertThat(service(failing).exists("remote:Library/a.mkv")).isNull()
        assertThat(noRclone.exists("remote:Library/a.mkv")).isNull()
    }

    @Test
    fun `should move a file and tell why it failed`() {
        val arguments = File(dir, "arguments")

        assertThat(service("""echo "$@" > '${arguments.path}'""").moveFile("remote:A/a.mkv", "remote:B/b.mkv")).isNull()
        assertThat(arguments.readText().trim()).isEqualTo("moveto remote:A/a.mkv remote:B/b.mkv")
        assertThat(service(failing).moveFile("remote:A/a.mkv", "remote:B/b.mkv")).isEqualTo("ERROR : couldn't connect")
        assertThat(service("exit 7").moveFile("remote:A/a.mkv", "remote:B/b.mkv")).isEqualTo("rclone failed with exit code 7")
        assertThat(noRclone.moveFile("remote:A/a.mkv", "remote:B/b.mkv")).isNotBlank()
    }

    @Test
    fun `should list a single file which rclone gives as an object`() {
        assertThat(service("""echo '{"Path":"a.mkv"}'""").getFilesInPath("remote:Movies/A/")).containsExactly("remote:Movies/A/a.mkv")
    }

    @Test
    fun `should not list a folder whose listing can not be read`() {
        val errors = expectedErrors(CloudFileService::class.java) {
            assertThat(service("echo 'not json {'").getFilesInPath("remote:Movies/A/")).isNull()
        }

        assertThat(errors).isNotEmpty()
    }

    @Test
    fun `should try again when the remote limits the requests`() {
        val calls = File(dir, "calls")
        val script = """
            echo x >> '${calls.path}'
            if [ "$(wc -l < '${calls.path}')" -lt 2 ]; then echo "rate limit exceeded" >&2; exit 1; fi
            echo '[{"Path":"a.mkv"}]'
        """.trimIndent()

        assertThat(service(script).getFilesInPathWithRetries("remote:Movies/A/", 1)).containsExactly("remote:Movies/A/a.mkv")
        assertThat(calls.readLines()).hasSize(2)
    }
}

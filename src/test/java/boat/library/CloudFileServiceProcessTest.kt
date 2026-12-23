package boat.library

import boat.expectedErrors
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

internal class CloudFileServiceProcessTest {

    private fun fakeRclone(dir: File, script: String): String =
        File(dir, "rclone").apply {
            writeText("#!/bin/sh\n$script\n")
            setExecutable(true)
        }.path

    @Test
    fun `should read a large listing without waiting`(@TempDir tempDir: Path) {
        // about 1 MB, more than the pipe holds: rclone has to be read while it runs
        val rclone = fakeRclone(
            tempDir.toFile(),
            """awk 'BEGIN { printf "["; for (i = 0; i < 20000; i++) printf "%s{\"Path\":\"Movie %05d.mkv\"}", (i ? "," : ""), i; print "]" }'"""
        )
        val start = System.nanoTime()

        val files = CloudFileService(RcloneClient(rclone)).getFilesInPathWithRetries("remote:Movies/M/", 0)

        assertThat(files).hasSize(20_000)
        assertThat(files.first()).isEqualTo("remote:Movies/M/Movie 00000.mkv")
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(4_000)
    }

    @Test
    fun `should not hang on lots of error output`(@TempDir tempDir: Path) {
        val rclone = fakeRclone(
            tempDir.toFile(),
            """awk 'BEGIN { for (i = 0; i < 5000; i++) print "NOTICE: some message which is repeated a lot of times" > "/dev/stderr" }'; echo '[{"Path":"a.mkv"}]'"""
        )

        assertThat(CloudFileService(RcloneClient(rclone)).getFilesInPathWithRetries("remote:Movies/A/", 0)).containsExactly("remote:Movies/A/a.mkv")
    }

    @Test
    fun `should stop rclone after the timeout`(@TempDir tempDir: Path) {
        val rclone = fakeRclone(tempDir.toFile(), "sleep 30")
        val start = System.nanoTime()

        val files = CloudFileService(RcloneClient(rclone), listingTimeoutSeconds = 1).getFilesInPathWithRetries("remote:Movies/A/", 0)

        assertThat(files).isEmpty()
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000)
    }

    @Test
    fun `should treat a missing folder as empty`(@TempDir tempDir: Path) {
        val rclone = fakeRclone(tempDir.toFile(), """echo "ERROR : error listing: directory not found" >&2; exit 3""")

        assertThat(CloudFileService(RcloneClient(rclone)).getFilesInPathWithRetries("remote:Movies/Q/", 0)).isEmpty()
    }

    @Test
    fun `should tell an empty folder apart from a failed listing`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()

        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, "echo '[]'"))).getFilesInPath("remote:Movies/Q/")).isNotNull().isEmpty()
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "directory not found" >&2; exit 3"""))).getFilesInPath("remote:Movies/Q/")).isNotNull().isEmpty()
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "couldn't connect" >&2; exit 1"""))).getFilesInPath("remote:Movies/Q/")).isNull()
    }

    @Test
    fun `should return nothing if rclone is not installed`() {
        val errors = expectedErrors(CloudFileService::class.java) {
            assertThat(CloudFileService(RcloneClient("rclone-which-does-not-exist")).getFilesInPathWithRetries("remote:Movies/A/", 0)).isEmpty()
        }

        assertThat(errors).isNotEmpty()
    }

    @Test
    fun `should tell if a folder can be listed`(@TempDir tempDir: Path) {
        assertThat(CloudFileService(RcloneClient(fakeRclone(tempDir.toFile(), "echo '[]'"))).isDirectoryReachable("remote:Library")).isTrue()
        assertThat(CloudFileService(RcloneClient(fakeRclone(tempDir.toFile(), """echo "ERROR : directory not found" >&2; exit 3"""))).isDirectoryReachable("remote:Library")).isFalse()
        assertThat(CloudFileService(RcloneClient(File(tempDir.toFile(), "no-rclone").path)).isDirectoryReachable("remote:Library")).isFalse()
    }

    @Test
    fun `should read the free space of the remote`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo '{"total":1000,"used":400,"free":600}'"""))).getFreeSpaceInBytes("remote:Library")).isEqualTo(600L)
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo '{"used":400}'"""))).getFreeSpaceInBytes("remote:Library")).isNull()
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "ERROR : not supported" >&2; exit 1"""))).getFreeSpaceInBytes("remote:Library")).isNull()
        assertThat(CloudFileService(RcloneClient(File(dir, "no-rclone").path)).getFreeSpaceInBytes("remote:Library")).isNull()
    }

    @Test
    fun `should list a folder with the folders first`(@TempDir tempDir: Path) {
        val rclone = fakeRclone(
            tempDir.toFile(),
            """echo '[{"Path":"b.mkv","Name":"b.mkv","Size":10,"ModTime":"2026-01-02T03:04:05Z","IsDir":false},{"Path":"Z","Name":"Z","Size":-1,"IsDir":true},{"Path":"a.srt","Name":"a.srt","Size":1,"IsDir":false}]'"""
        )

        assertThat(CloudFileService(RcloneClient(rclone)).listDirectory("remote:Library/Movies")).containsExactly(
            CloudFileService.RemoteEntry("Z", true, -1, null),
            CloudFileService.RemoteEntry("a.srt", false, 1, null),
            CloudFileService.RemoteEntry("b.mkv", false, 10, "2026-01-02T03:04:05Z"),
        )
        assertThat(CloudFileService(RcloneClient(fakeRclone(tempDir.toFile(), """echo "ERROR : directory not found" >&2; exit 3"""))).listDirectory("remote:Library/X")).isNull()
    }

    @Test
    fun `should delete a single file`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val arguments = File(dir, "arguments")

        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "$@" > '${arguments.path}'"""))).deleteFile("remote:Library/Movies/a.mkv")).isNull()
        assertThat(arguments.readText().trim()).isEqualTo("deletefile remote:Library/Movies/a.mkv")
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "ERROR : Movies: is a directory not a file" >&2; exit 1"""))).deleteFile("remote:Library/Movies"))
            .isEqualTo("ERROR : Movies: is a directory not a file")
    }

    @Test
    fun `should delete a folder with its files`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val arguments = File(dir, "arguments")

        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "$@" > '${arguments.path}'"""))).deleteDirectory("remote:Library/Series-Shows/A/x")).isNull()
        assertThat(arguments.readText().trim()).isEqualTo("purge remote:Library/Series-Shows/A/x")
    }

    @Test
    fun `should list the folders and delete an empty one`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val arguments = File(dir, "arguments")

        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo '[{"Path":"b"},{"Path":"A/x"}]'"""))).listDirectoriesRecursively("remote:Library")).containsExactly("A/x", "b")
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "$@" > '${arguments.path}'"""))).deleteEmptyDirectory("remote:Library/Movies/A/x")).isNull()
        assertThat(arguments.readText().trim()).isEqualTo("rmdir remote:Library/Movies/A/x")
        assertThat(CloudFileService(RcloneClient(fakeRclone(dir, """echo "ERROR : directory not empty" >&2; exit 1"""))).deleteEmptyDirectory("remote:Library/Movies/A/x"))
            .isEqualTo("ERROR : directory not empty")
    }

    @Test
    fun `should list the files with their size`(@TempDir tempDir: Path) {
        val rclone = fakeRclone(tempDir.toFile(), """echo '[{"Path":"b/x.mkv","Size":5},{"Path":"A/y.mkv","Size":7}]'""")

        assertThat(CloudFileService(RcloneClient(rclone)).listFilesWithSizeRecursively("remote:Library"))
            .containsExactly(CloudFileService.RemoteFile("A/y.mkv", 7), CloudFileService.RemoteFile("b/x.mkv", 5))
    }

    @Test
    fun `should list a folder only once when it is asked for at the same time`(@TempDir tempDir: Path) {
        val calls = File(tempDir.toFile(), "calls")
        val rclone = fakeRclone(tempDir.toFile(), """echo x >> '${calls.path}'; sleep 1; echo '[{"Path":"a.mkv"}]'""")
        val service = CloudFileService(RcloneClient(rclone))

        val results = java.util.concurrent.Executors.newFixedThreadPool(3).use { executor ->
            (1..3).map { executor.submit<List<String>?> { service.getFilesInPath("remote:Movies/A/") } }.map { it.get() }
        }

        assertThat(results).allMatch { it == listOf("remote:Movies/A/a.mkv") }
        assertThat(calls.readLines()).hasSize(1)
    }

    @Test
    fun `should list a folder again once its listing ended`(@TempDir tempDir: Path) {
        val calls = File(tempDir.toFile(), "calls")
        val rclone = fakeRclone(tempDir.toFile(), """echo x >> '${calls.path}'; echo '[{"Path":"a.mkv"}]'""")
        val service = CloudFileService(RcloneClient(rclone))

        service.getFilesInPath("remote:Movies/A/")
        service.getFilesInPath("remote:Movies/A/")

        assertThat(calls.readLines()).hasSize(2)
    }
}


package boat.library

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** A library on a local folder is listed directly, without rclone; remotes still go through rclone. */
internal class CloudFileServiceLocalListingTest {

    /** rclone must not be called for a local folder. */
    private val service = CloudFileService(RcloneClient("rclone-which-does-not-exist"))

    private fun library(tempDir: Path): File {
        val root = File(tempDir.toFile(), "library")
        File(root, "Movies/a/A Movie (2020)").mkdirs()
        File(root, "Movies/a/A Movie (2020)/A Movie (2020).mkv").writeText("12345")
        File(root, "Movies/a/Another Movie (2021)").mkdirs()
        File(root, "Movies/a/Another Movie (2021)/Another Movie (2021).mkv").writeText("1")
        File(root, "Movies/a/empty").mkdirs()
        File(root, "transfer/0/Some Download").mkdirs()
        File(root, "transfer/0/Some Download/part.mkv").writeText("1")
        File(root, "transfer/0/single.mkv").writeText("1")
        return root
    }

    @Test
    fun `should tell local paths from remotes`() {
        assertThat(CloudFileService.isLocalPath("/mnt/library/Movies/a/")).isTrue()
        assertThat(CloudFileService.isLocalPath("remote:Movies/a/")).isFalse()
        assertThat(CloudFileService.isLocalPath("remote:/Movies/a/")).isFalse()
        assertThat(CloudFileService.isLocalPath("Movies/a/")).isFalse()
        assertThat(CloudFileService.isLocalPath("~/Movies/a/")).isFalse()
    }

    @Test
    fun `should list a local letter folder recursively with files and folders like rclone`(@TempDir tempDir: Path) {
        val folder = library(tempDir).path + "/Movies/a/"

        assertThat(service.getFilesInPathWithRetries(folder, 0)).containsExactly(
            folder + "A Movie (2020)",
            folder + "A Movie (2020)/A Movie (2020).mkv",
            folder + "Another Movie (2021)",
            folder + "Another Movie (2021)/Another Movie (2021).mkv",
            folder + "empty",
        )
        assertThat(service.getFilesInPath(folder)).hasSize(5)
        assertThat(service.getFilesInPath(folder)).hasSize(5)
    }

    @Test
    fun `should list a local transfer folder only one level deep`(@TempDir tempDir: Path) {
        val folder = library(tempDir).path + "/transfer/0/"

        assertThat(service.getFilesInPath(folder)).containsExactly(folder + "single.mkv", folder + "Some Download")
    }

    @Test
    fun `should give an empty listing for a missing local folder`(@TempDir tempDir: Path) {
        assertThat(service.getFilesInPath(library(tempDir).path + "/Movies/q/")).isEmpty()
    }

    @Test
    fun `should give no listing if the local path is not a folder`(@TempDir tempDir: Path) {
        val file = File(tempDir.toFile(), "file").apply { writeText("1") }

        assertThat(service.getFilesInPath(file.path + "/")).isNull()
    }

    @Test
    fun `should skip symbolic links like rclone`(@TempDir tempDir: Path) {
        val root = library(tempDir)
        Files.createSymbolicLink(File(root, "Movies/a/link.mkv").toPath(), File(root, "transfer/0/single.mkv").toPath())
        Files.createSymbolicLink(File(root, "Movies/a/linked folder").toPath(), File(root, "transfer").toPath())

        assertThat(service.getFilesInPath(root.path + "/Movies/a/")).noneMatch { it.contains("link") }
    }

    @Test
    fun `should list the files and folders below a local library for the admin pages`(@TempDir tempDir: Path) {
        val root = library(tempDir).path

        assertThat(service.listFilesRecursively(root)).containsExactly(
            "Movies/a/A Movie (2020)/A Movie (2020).mkv",
            "Movies/a/Another Movie (2021)/Another Movie (2021).mkv",
            "transfer/0/single.mkv",
            "transfer/0/Some Download/part.mkv",
        )
        assertThat(service.listDirectoriesRecursively(root)).containsExactly(
            "Movies", "Movies/a", "Movies/a/A Movie (2020)", "Movies/a/Another Movie (2021)", "Movies/a/empty",
            "transfer", "transfer/0", "transfer/0/Some Download",
        )
        assertThat(service.listFilesWithSizeRecursively("$root/Movies")).containsExactly(
            CloudFileService.RemoteFile("a/A Movie (2020)/A Movie (2020).mkv", 5),
            CloudFileService.RemoteFile("a/Another Movie (2021)/Another Movie (2021).mkv", 1),
        )
    }

    @Test
    fun `should give no recursive listing for a missing local folder, like rclone`(@TempDir tempDir: Path) {
        val missing = File(tempDir.toFile(), "missing").path

        assertThat(service.listFilesRecursively(missing)).isNull()
        assertThat(service.listDirectoriesRecursively(missing)).isNull()
        assertThat(service.listFilesWithSizeRecursively(missing)).isNull()
    }

    @Test
    fun `should still list remotes with rclone`(@TempDir tempDir: Path) {
        val rclone = File(tempDir.toFile(), "rclone").apply {
            writeText("#!/bin/sh\necho '[{\"Path\":\"a.mkv\"}]'\n")
            setExecutable(true)
        }.path

        assertThat(CloudFileService(RcloneClient(rclone)).getFilesInPath("remote:Movies/a/")).containsExactly("remote:Movies/a/a.mkv")
    }

    @Test
    fun `should stop a local listing at a folder which can't be read`(@TempDir tempDir: Path) {
        val root = library(tempDir).toPath()
        val visitor = CloudFileService.LocalListingVisitor(root)
        Files.walkFileTree(root, visitor)
        assertThat(visitor.unreadable).isNull()
        assertThat(visitor.entries.map { it.path }).contains("Movies/a/A Movie (2020)/A Movie (2020).mkv")

        // on a mount an error of the remote (a rate limit, a timeout) comes as an I/O error of the folder
        val unreadable = root.resolve("Movies/b")
        assertThat(visitor.visitFileFailed(unreadable, java.nio.file.AccessDeniedException(unreadable.toString())))
            .isEqualTo(java.nio.file.FileVisitResult.TERMINATE)
        assertThat(visitor.unreadable?.first).isEqualTo(unreadable)
    }

    @Test
    fun `should stop a local listing at a folder which can only be read in part`(@TempDir tempDir: Path) {
        val root = library(tempDir).toPath()
        val visitor = CloudFileService.LocalListingVisitor(root)
        val folder = root.resolve("Movies/a")

        assertThat(visitor.postVisitDirectory(folder, java.io.IOException("Input/output error")))
            .isEqualTo(java.nio.file.FileVisitResult.TERMINATE)
        assertThat(visitor.unreadable?.first).isEqualTo(folder)
    }

    @Test
    fun `should go on with a local listing if a file is gone during it`(@TempDir tempDir: Path) {
        val root = library(tempDir).toPath()
        val visitor = CloudFileService.LocalListingVisitor(root)
        val moved = root.resolve("Movies/a/moved.mkv")

        assertThat(visitor.visitFileFailed(moved, java.nio.file.NoSuchFileException(moved.toString())))
            .isEqualTo(java.nio.file.FileVisitResult.CONTINUE)
        assertThat(visitor.postVisitDirectory(root.resolve("Movies/a"), null)).isEqualTo(java.nio.file.FileVisitResult.CONTINUE)
        assertThat(visitor.unreadable).isNull()
    }
}

package boat.library

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration

/** Runs a stand-in shell script instead of rclone, so the process handling is tested without rclone installed. */
internal class RcloneUploaderProcessTest {

    @TempDir
    lateinit var dir: File

    private val url = "https://cdn.example.org/dl/secret-token/file.mkv"

    /** A fake rclone, [lsjson] and [copyurl] are the shell bodies of the two commands, the arguments go to args.txt. */
    private fun fakeRclone(lsjson: String = "exit 3", copyurl: String = "exit 0"): RcloneUploader {
        val script = File(dir, "rclone.sh")
        script.writeText(
            """
            |#!/bin/sh
            |echo "$@" >> "${File(dir, "args.txt").path}"
            |for arg in "$@"; do
            |  case "${'$'}arg" in
            |    lsjson) $lsjson ;;
            |    copyurl) $copyurl ;;
            |  esac
            |done
            |exit 9
            |""".trimMargin()
        )
        script.setExecutable(true)
        return RcloneUploader("1s", RcloneClient(script.path))
    }

    private fun calls() = File(dir, "args.txt").takeIf { it.exists() }?.readLines() ?: emptyList()

    @Test
    fun shouldPassTheArgumentsAndReportTheProgress() {
        val uploader = fakeRclone(
            copyurl = """
                echo "2026/12/01 09:33:04 NOTICE:   100 KiB / 300 KiB, 33%, 100 KiB/s, ETA 2s"
                echo "2026/12/01 09:33:05 INFO  : downloading $url"
                echo "2026/12/01 09:33:06 NOTICE:   300 KiB / 300 KiB, 100%, 150 KiB/s, ETA 0s"
                exit 0
            """.trimIndent()
        )
        val updates = mutableListOf<RcloneProgress>()

        assertThat(uploader.copyUrl(url, "remote:Movies/It's here.mkv") { updates.add(it) }).isTrue

        assertThat(updates.map { it.transferredBytes }).containsExactly(100 * 1024L, 300 * 1024L)
        assertThat(updates.first().eta).isEqualTo(Duration.ofSeconds(2))
        val copyCall = calls().single()
        assertThat(copyCall).contains("--retries 1", "--stats 1s", "--stats-one-line", "copyurl $url remote:Movies/Its here.mkv")
    }

    @Test
    fun shouldFindAFreeNameNextToAnotherFile() {
        // 'a.mkv' has other content, its first free name is taken as well
        val taken = fakeRclone(lsjson = "case \"\$*\" in *dup2*) exit 3 ;; *) echo '{\"Size\":5,\"IsDir\":false}'; exit 0 ;; esac")
        assertThat(taken.freePathFor("remote:Movies/a.b.mkv", 9)).isEqualTo("remote:Movies/a.b.dup2.mkv")
        // the same size is the upload of an earlier try
        assertThat(taken.freePathFor("remote:Movies/a.b.mkv", 5)).isEqualTo("remote:Movies/a.b.mkv")
        assertThat(fakeRclone(lsjson = "exit 3").freePathFor("remote:Movies/a.b.mkv", 9)).isEqualTo("remote:Movies/a.b.mkv")
        // not known: it must not be overwritten
        assertThatThrownBy { fakeRclone(lsjson = "exit 1").freePathFor("remote:Movies/a.b.mkv", 9) }.hasMessageContaining("can't tell")
    }

    @Test
    fun shouldFailOnAnExitCodeOtherThanZero() {
        val uploader = fakeRclone(copyurl = """echo "2026/10/21 07:08:55 ERROR : Attempt 1/3 failed"; exit 1""")

        assertThat(uploader.copyUrl(url, "remote:Movies/a.mkv")).isFalse
    }

    @Test
    fun shouldKeepGoingWhenTheProgressCallbackFails() {
        val uploader = fakeRclone(copyurl = """echo "Transferred: 1 KiB / 2 KiB, 50%, 1 KiB/s, ETA 1s"; exit 0""")
        var calls = 0

        assertThat(uploader.copyUrl(url, "remote:Movies/a.mkv") { calls++; error("broken") }).isTrue
        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun shouldFailWhenRcloneCanNotBeStarted() {
        val uploader = RcloneUploader("1s", RcloneClient(File(dir, "missing-rclone").path))

        assertThat(uploader.copyUrl(url, "remote:Movies/a.mkv", 10)).isFalse
        assertThat(uploader.existingFileSize("remote:Movies/a.mkv")).isNull()
    }

    @Test
    fun shouldSkipAFileWhichIsAlreadyComplete() {
        val uploader = fakeRclone(lsjson = """echo '{"Path":"a.mkv","Size":1000,"IsDir":false}'; exit 0""", copyurl = "exit 1")
        val updates = mutableListOf<RcloneProgress>()

        assertThat(uploader.copyUrl(url, "remote:Movies/a.mkv", 1000) { updates.add(it) }).isTrue

        assertThat(updates).containsExactly(RcloneProgress.SKIPPED)
        assertThat(calls()).hasSize(1)
        assertThat(calls().single()).contains("lsjson --stat remote:Movies/a.mkv")
    }

    @Test
    fun shouldDownloadAgainIfTheSizeDiffers() {
        val uploader = fakeRclone(lsjson = """echo '{"Size":500,"IsDir":false}'; exit 0""", copyurl = "exit 0")

        assertThat(uploader.copyUrl(url, "remote:Movies/a.mkv", 1000)).isTrue
        assertThat(calls()).hasSize(2)
    }

    @Test
    fun shouldTellNoSizeForFoldersMissingFilesAndUnreadableAnswers() {
        assertThat(fakeRclone(lsjson = """echo '{"Size":-1,"IsDir":true}'; exit 0""").existingFileSize("r:a")).isNull()
        assertThat(fakeRclone(lsjson = """echo '{"Size":-1,"IsDir":false}'; exit 0""").existingFileSize("r:a")).isNull()
        assertThat(fakeRclone(lsjson = """echo '{"IsDir":false}'; exit 0""").existingFileSize("r:a")).isNull()
        assertThat(fakeRclone(lsjson = "exit 3").existingFileSize("r:a")).isNull()
        assertThat(fakeRclone(lsjson = "echo 'not json {'; exit 0").existingFileSize("r:a")).isNull()
        assertThat(fakeRclone(lsjson = """echo '{"Size":42}'; exit 0""").existingFileSize("r:a")).isEqualTo(42)
    }
}

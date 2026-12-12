package boat.utilities

import boat.library.RcloneClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class RcloneUploaderTest {

    @Test
    fun shouldDetectRcloneErrorLines() {
        assertThat(RcloneUploader.isErrorLine("2026/10/21 07:08:55 ERROR : Attempt 1/3 failed with 1 errors and: CopyURL failed: 404 File not found")).isTrue()
        assertThat(RcloneUploader.isErrorLine("2026/10/21 07:08:55 CRITICAL: Failed to create file system")).isTrue()
    }

    @Test
    fun shouldNotDetectOtherLinesAsErrors() {
        assertThat(RcloneUploader.isErrorLine("2026/10/21 07:08:55 NOTICE: Config file not found - using defaults")).isFalse()
        assertThat(RcloneUploader.isErrorLine("Transferred: 1.907 MiB / 1.907 MiB, 100%, 0 B/s, ETA -")).isFalse()
        assertThat(RcloneUploader.isErrorLine("2026/10/21 07:08:55 INFO  : MY_ERROR_MOVIE.mkv: Copied (new)")).isFalse()
        assertThat(RcloneUploader.isErrorLine("2026/10/21 07:08:55 INFO  : Hard ERROR: Part 2.mkv: Copied (new)")).isFalse()
    }

    @Test
    fun shouldVerifyCertificatesByDefault() {
        assertThat(RcloneClient.certificateArguments(false)).isEmpty()
        assertThat(RcloneClient.certificateArguments(true)).containsExactly("--no-check-certificate")
    }

    @Test
    fun shouldNotLogTheDirectLinkOfTheHoster() {
        val url = "https://cdn42.example.org/dl/Tok3nAbc/Name.mkv"

        assertThat(RcloneUploader.withoutLink("rclone --retries 1 copyurl $url remote:Movies/N/Name.mkv", url))
            .isEqualTo("rclone --retries 1 copyurl https://cdn42.example.org/… remote:Movies/N/Name.mkv")
        assertThat(RcloneUploader.withoutLink("ERROR : Failed to copyurl: Get \"$url\": EOF", url)).doesNotContain("Tok3nAbc")
        assertThat(RcloneUploader.withoutLink("no link here", "")).isEqualTo("no link here")
    }

    @Test
    fun shouldParseRcloneStatsOneLineOutput() {
        val progress = RcloneUploader.parseProgress("2026/12/01 09:33:04 NOTICE:       100 MiB / 500 MiB, 20%, 25.500 MiB/s, ETA 16s")

        assertThat(progress).isEqualTo(
            RcloneProgress(
                transferredBytes = 100L * 1024 * 1024,
                totalBytes = 500L * 1024 * 1024,
                speedBytesPerSecond = (25.5 * 1024 * 1024).toLong(),
                eta = Duration.ofSeconds(16),
            )
        )
    }

    @Test
    fun shouldParseCompoundEtaUnitsAndUnknownEta() {
        val compound = RcloneUploader.parseProgress("2026/12/01 09:33:04 NOTICE: 1.500 GiB / 2.000 GiB, 75%, 10 MiB/s, ETA 1h2m3s")
        assertThat(compound?.eta).isEqualTo(Duration.ofHours(1).plusMinutes(2).plusSeconds(3))
        assertThat(compound?.transferredBytes).isEqualTo((1.5 * 1024 * 1024 * 1024).toLong())

        val unknown = RcloneUploader.parseProgress("Transferred: 1.907 MiB / 1.907 MiB, 100%, 0 B/s, ETA -")
        assertThat(unknown).isNotNull
        assertThat(unknown?.speedBytesPerSecond).isZero()
        assertThat(unknown?.eta).isNull()
    }

    @Test
    fun shouldIgnoreNonProgressLogLines() {
        assertThat(RcloneUploader.parseProgress("2026/12/01 09:33:04 INFO  : movie.mkv: Copied (new)")).isNull()
        assertThat(RcloneUploader.parseProgress("2026/12/01 09:33:04 ERROR : Attempt 1/3 failed")).isNull()
    }
}

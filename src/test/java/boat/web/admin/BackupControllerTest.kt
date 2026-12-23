package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus

internal class BackupControllerTest {

    private val cloudFileService: CloudFileService = mockk()
    private var libraryRoot: String? = "remote:Library"
    private val controller = BackupController(cloudFileService, BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } })

    private fun assertFails(message: String) {
        val response = controller.exportLibrary()
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).startsWith("./backup?message=").contains(message)
    }

    @Test
    fun shouldOfferTheDownloadAndShowAnError() {
        assertThat(controller.backupPage("no backup written")).contains("action=\"./exportLibrary\"", "no backup written")
    }

    @Test
    fun shouldDownloadTheTitlesAsText() {
        every { cloudFileService.listFilesRecursively("remote:Library") } returns listOf("Movies/E/École (2009) {tmdb-1}.mkv")

        val response = controller.exportLibrary()

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION)).matches("attachment; filename=\"boat-library-\\d{4}-\\d{2}-\\d{2}\\.txt\"")
        assertThat(response.headers.contentType.toString()).isEqualTo("text/plain;charset=UTF-8")
        assertThat(response.body as String).endsWith("\nMovie | {tmdb-1} | École (2009)\n")
    }

    @Test
    fun shouldWriteNoBackupWhichIsIncompleteOrEmpty() {
        every { cloudFileService.listFilesRecursively(any()) } returns null
        assertFails("can%27t+be+listed")
        every { cloudFileService.listFilesRecursively(any()) } returns listOf("Movies/K/Kevu.mkv")
        assertFails("no+titles")
        libraryRoot = " "
        assertFails("RCLONEDIR")
    }
}

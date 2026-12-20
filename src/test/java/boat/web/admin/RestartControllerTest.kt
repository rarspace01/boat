package boat.web.admin

import boat.jobs.ShutdownService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus

/** The restart buttons of the admin page. */
internal class RestartControllerTest {

    private val shutdownService: ShutdownService = mockk {
        every { shutdownWhenNoUploadIsRunning(any()) } returns "shutting down/restarting after the running upload (at most 60 min)"
        every { shutdownNow(any()) } returns "restarting now"
    }
    private val controller = RestartController(shutdownService)

    @Test
    fun shouldRestartAfterTheRunningUpload() {
        val response = controller.restart()

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).startsWith("../admin?message=shutting+down%2Frestarting+after")
        verify(exactly = 0) { shutdownService.shutdownNow(any()) }
    }

    @Test
    fun shouldRestartNow() {
        assertThat(controller.restartNow().headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("../admin?message=restarting+now")
        verify(exactly = 1) { shutdownService.shutdownNow(any()) }
    }
}

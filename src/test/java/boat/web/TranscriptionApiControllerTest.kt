package boat.web

import boat.subtitles.TranscriptionAudio
import boat.subtitles.TranscriptionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import java.io.File

internal class TranscriptionApiControllerTest {

    private val transcriptions: TranscriptionService = mockk()
    private val audio: TranscriptionAudio = mockk()
    private val controller = TranscriptionApiController(transcriptions, audio)
    private val anna = UsernamePasswordAuthenticationToken("anna", null)

    private fun audioStatus(video: TranscriptionService.Video): Int {
        every { transcriptions.video("1", "anna/pc") } returns video
        return MockHttpServletResponse().also { controller.audio("1", "pc", anna, it) }.status
    }

    @Test
    fun `should answer 503 while the library isn't there, which the clients ask again on`() {
        every { transcriptions.notConfiguredReason } returns "not mounted"
        every { transcriptions.complete("1", "anna/pc", any(), "en", 0.9, "small") } returns TranscriptionService.Result.Unavailable("not mounted")

        val claim = controller.claim("pc", anna)
        val result = controller.result("1", "pc", "en", MockHttpServletRequest(), anna, 0.9, "small")

        assertThat(listOf(claim, result).map { it.statusCode.value() to it.body }).containsOnly(503 to "not mounted")
        assertThat(audioStatus(TranscriptionService.Video.Unavailable("not mounted"))).isEqualTo(503)
        verify(exactly = 0) { audio.stream(any(), any(), any()) }
    }

    @Test
    fun `should give up on a video without an audio track and send its client on`() {
        every { audio.stream(any(), any(), any()) } returns TranscriptionAudio.Result.NoAudio
        every { transcriptions.failForGood("1", "anna/pc", "the video has no audio track") } returns true

        assertThat(audioStatus(TranscriptionService.Video.Found(File("Kebi.mkv")))).isEqualTo(409)

        verify(exactly = 1) { transcriptions.failForGood("1", "anna/pc", "the video has no audio track") }
    }

    @Test
    fun `should give up on a video which is gone and tell it from one of another client`() {
        every { transcriptions.failForGood(any(), any(), any()) } returns true

        assertThat(audioStatus(TranscriptionService.Video.Gone)).isEqualTo(422)
        assertThat(audioStatus(TranscriptionService.Video.NotYours)).isEqualTo(409)

        verify(exactly = 1) { transcriptions.failForGood("1", "anna/pc", "the video is gone") }
    }
}

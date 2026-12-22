package boat.web.admin

import boat.subtitles.SubtitleFitRecord
import boat.subtitles.SubtitleFitService
import boat.subtitles.SubtitleFitService.Verdict
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SubtitleFitControllerTest {

    private val fits: SubtitleFitService = mockk(relaxed = true) {
        every { notConfiguredReason } returns null
        every { listing } returns null
        every { current } returns null
        every { message } returns null
        every { minimumFit } returns 0.5
    }
    private val controller = SubtitleFitController(fits)

    @Test
    fun `should list the subtitles by how well they fit`() {
        val poor = SubtitleFitRecord("Movies/K/Kebi.en.srt", "Movies/K/Kebi.mkv", fit = 0.12, offsetSeconds = 2.2, scale = 0.999)
        val shifted = SubtitleFitRecord("Movies/K/Kebi.de.srt", "Movies/K/Kebi.mkv", fit = 0.9, offsetSeconds = -7.94, scale = 1.0)
        every { fits.checked("Movies/K") } returns listOf(poor, shifted)
        every { fits.verdict(poor) } returns Verdict.POOR
        every { fits.verdict(shifted) } returns Verdict.SHIFTED
        every { fits.queued } returns 3
        every { fits.isRunning } returns true

        val page = controller.subtitleFitPage("/Movies/K/")

        assertThat(page).contains(
            "Poor fit [1]", "Movies/K/Kebi.en.srt", "12 %", "2.2 s later, stretched by 0.999", "below 50 %",
            "Wrong timing [1]", "7.9 s earlier<", "3 waiting", "Stop", "refresh", "value=\"Movies/K\"",
        )
        assertThat(page).doesNotContain("Good [")
    }

    @Test
    fun `should only check a folder below the library`() {
        every { fits.check("Movies/K") } returns true

        assertThat(controller.checkSubtitleFit("Movies/K/").headers.location.toString()).isEqualTo("./subtitleFit?folder=Movies%2FK")
        assertThat(controller.checkSubtitleFit("../etc").headers.location.toString()).contains("invalid")
        assertThat(controller.checkSubtitleFit("").headers.location.toString()).contains("invalid")

        verify(exactly = 1) { fits.check(any()) }
    }
}

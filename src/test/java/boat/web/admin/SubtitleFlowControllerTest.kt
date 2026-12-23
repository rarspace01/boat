package boat.web.admin

import boat.core.BoatSettings
import boat.reencode.ReencodeAnalysisService
import boat.subtitles.SubtitleEmbedRecord
import boat.subtitles.SubtitleEmbedding
import boat.subtitles.SubtitleFlow
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SubtitleFlowControllerTest {

    private val flow: SubtitleFlow = mockk(relaxed = true)
    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private val embedding: SubtitleEmbedding = mockk(relaxed = true)

    private fun page(library: String) = SubtitleFlowController(flow, analysis, mockk(relaxed = true), embedding, BoatSettings.of(BoatSettings.RCLONE_DIR to library))

    @Test
    fun `should show how far it is and what it found`(@TempDir base: File) {
        every { flow.state } returns SubtitleFlow.State.Idle
        assertThat(page("remote:Library").page()).contains("needs RCLONEDIR to be a local folder", "disabled")
        assertThat(page(base.path).page()).contains("startAddSubtitles", "written next to the videos").doesNotContain("disabled", "Into the videos")

        every { flow.state } returns SubtitleFlow.State.Running(Instant.now())
        every { analysis.state } returns ReencodeAnalysisService.State.Running(Instant.now(), true)
        assertThat(page(base.path).page()).contains("reading the videos, 0 of 0 found so far", "stopAddSubtitles", "refresh")

        every { flow.state } returns SubtitleFlow.State.Done(Instant.now(), SubtitleFlow.Outcome(10, 6, mapOf("ja" to 4, "en" to 2), 3, 1, 0, 2, 0, 0))
        every { embedding.failed() } returns listOf(SubtitleEmbedRecord("Movies/Kebi.ja.srt", "Movies/Kebi.mkv", "Kebi.ja.srt", "ja", 1, "no space"))
        assertThat(page(base.path).page()).contains("6 of 10 videos", "3 queued to download", "2 couldn", "Japanese 4, English 2", "Movies/Kebi.ja.srt: no space", "retryEmbedding")
    }

    @Test
    fun `should start, stop and try again`(@TempDir base: File) {
        val controller = page(base.path)
        listOf(controller.start(), controller.stop(), controller.retryEmbedding()).forEach { assertThat(it.statusCode.is3xxRedirection).isTrue() }
        verify { flow.start(); flow.stop(); embedding.retryFailed() }
    }
}

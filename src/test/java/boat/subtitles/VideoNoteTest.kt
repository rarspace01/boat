package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class VideoNoteTest {

    @Test
    fun `should read what it writes`() {
        listOf(
            VideoNote("ja", "mlx-community/whisper-large-v3", "de5b6c81061e89f8", 4711), VideoNote("de", null, "0000000000020000", 1), VideoNote(null, null, "0000000000020000", 1),
        ).forEach { note ->
            assertThat(VideoNote.parse(note.text())).isEqualTo(note)
            assertThat(VideoNote.parse(VideoNote.comment("mine", note))).isEqualTo(note)
        }
        assertThat(VideoNote.parse("a boat: big")).isNull()
        assertThat(VideoNote.parse(null)).isNull()
    }

    @Test
    fun `should replace the older note in a comment`() {
        val first = VideoNote(null, null, "0000000000020000", 1)
        val second = first.copy(language = "ja")

        assertThat(VideoNote.comment(VideoNote.comment("mine", first), second)).isEqualTo("mine [${second.text()}]")
        assertThat(VideoNote.comment(null, first)).isEqualTo("[${first.text()}]")
    }

    @Test
    fun `should only take the name of a model`() {
        assertThat(VideoNote.model("large-v3-turbo")).isEqualTo("large-v3-turbo")
        assertThat(VideoNote.model("x; osdb=1]")).isNull()
        assertThat(VideoNote.model(null)).isNull()
    }

    @Test
    fun `should listen to the track in a wanted language, else to the first`() {
        assertThat(AudioTracks.pick(listOf("ger", "jpn"), listOf("ja"))).isEqualTo(1)
        assertThat(AudioTracks.pick(listOf("ger", null), listOf("ja"))).isEqualTo(0)
        assertThat(AudioTracks.pick(emptyList(), listOf("ja"))).isEqualTo(0)
    }
}

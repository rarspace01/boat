package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class SpokenLanguagesTest {

    @TempDir
    lateinit var library: File

    private val store = InMemorySpokenLanguageStore()
    private val video by lazy { File(library, "Kebi.mkv").apply { writeBytes(ByteArray(200_000) { it.toByte() }) } }

    private fun languages(tag: (File, String) -> Boolean) = SpokenLanguages(store, { it.run() }, tag)

    /** Like mkvpropedit: another start of the file, and a bit longer. */
    private fun change(file: File, language: String): Boolean {
        file.writeBytes(language.toByteArray() + file.readBytes())
        return true
    }

    @Test
    fun `should know the language and the original hash of a tagged video after it was renamed and boat restarted`() {
        val released = SpokenLanguages.Original(OpenSubtitlesHash.of(video)!!, video.length())

        languages(::change).heard(video, "ja")
        val renamed = File(library, "Kebi (2001).mkv").also { video.renameTo(it) }

        val restarted = languages(::change)
        val hash = OpenSubtitlesHash.of(renamed)!!
        assertThat(hash).isNotEqualTo(released.hash)
        assertThat(restarted.of(renamed)).isEqualTo("ja")
        assertThat(restarted.original(hash)).isEqualTo(released)

        // changed once more, the services still know the first one
        restarted.heard(renamed, "ja")
        assertThat(restarted.original(OpenSubtitlesHash.of(renamed)!!)).isEqualTo(released)
    }

    @Test
    fun `should know the language of a video which can't be tagged`() {
        val languages = languages { _, _ -> error("read only") }

        languages.heard(video, "de")

        assertThat(languages.of(video)).isEqualTo("de")
        assertThat(languages.of(File(library, "gone.mkv"))).isNull()
        assertThat(languages.original("0000000000000000")).isNull()
    }
}

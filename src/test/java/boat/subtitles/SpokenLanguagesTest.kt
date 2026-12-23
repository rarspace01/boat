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
        assertThat(restarted.original(renamed, hash)).isEqualTo(released)

        // changed once more, the services still know the first one
        restarted.heard(renamed, "ja")
        assertThat(restarted.original(renamed, OpenSubtitlesHash.of(renamed)!!)).isEqualTo(released)
    }

    @Test
    fun `should know the language of a video which can't be tagged`() {
        val languages = languages { _, _ -> error("read only") }

        languages.heard(video, "de")

        assertThat(languages.of(video)).isEqualTo("de")
        assertThat(languages.of(File(library, "gone.mkv"))).isNull()
        assertThat(languages.original(video, "0000000000000000")).isNull()
    }

    @Test
    fun `should read the note in the video when the database is lost`() {
        val note = VideoNote("ja", "large-v3-turbo", "de5b6c81061e89f8", 4711)
        val languages = SpokenLanguages(store, { it.run() }, { _, _ -> false }, readNote = { note })

        assertThat(languages.speaksOther(video, listOf("de"))).isEqualTo("ja")
        assertThat(languages.speaksOther(video, listOf("ja"))).isNull()
        assertThat(languages.original(video, "0")).isEqualTo(SpokenLanguages.Original("de5b6c81061e89f8", 4711))
        assertThat(languages.note(video)).isEqualTo(note)
    }

    @Test
    fun `should not take the language of a tagged second track for the one of the first`() {
        val languages = SpokenLanguages(store, { it.run() }, { _, _ -> error("not the first") }, track = { _, wanted -> if ("ja" in wanted) 1 else 0 })
        var done = false

        languages.heard(video, "ja", wanted = listOf("ja")) { done = true }

        assertThat(done).isTrue()
        assertThat(languages.of(video)).isNull()
    }

    @Test
    fun `should write the original hash before the language`() {
        val written = mutableListOf<String>()
        val languages = SpokenLanguages(store, { it.run() }, { _, _ -> written += "language"; true }, writeNote = { _, _ -> written += "note"; true })

        languages.heard(video, "ja")

        assertThat(written).containsExactly("note", "language")
    }
}

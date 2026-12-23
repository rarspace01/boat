package boat.subtitles

import boat.core.ShutdownGuard
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

internal class SpokenLanguagesTest {

    @TempDir
    lateinit var library: File

    private val store = InMemorySpokenLanguageStore()
    private val video by lazy { File(library, "Kebi.mkv").apply { writeBytes(ByteArray(200_000) { it.toByte() }) } }

    private fun languages(tag: (File, String) -> Boolean, guard: ShutdownGuard = ShutdownGuard()) = SpokenLanguages(store, { it.run() }, label = { file, language, _, beforeSwap ->
        VideoReplacement.replace(file, file, beforeSwap) { part ->
            file.copyTo(part)
            if (tag(part, language)) null else SubtitleEmbedder.Result.Failed("no")
        }
    }, guard = guard)

    /** Like mkvpropedit: another start of the file, and a bit longer. */
    private fun change(file: File, language: String): Boolean {
        file.writeBytes(language.toByteArray() + file.readBytes())
        return true
    }

    @Test
    fun `should know the language and the original hash of a tagged video after it was renamed and boat restarted`() {
        val released = SpokenLanguages.Original(OpenSubtitlesHash.of(video)!!, video.length())

        val languages = languages(::change)
        languages.heard(video, "ja")
        // the video itself waits
        assertThat(OpenSubtitlesHash.of(video)).isEqualTo(released.hash)
        assertThat(languages.write(video)).isTrue()
        val renamed = File(library, "Kebi (2001).mkv").also { video.renameTo(it) }

        val restarted = languages(::change)
        val hash = OpenSubtitlesHash.of(renamed)!!
        assertThat(hash).isNotEqualTo(released.hash)
        assertThat(restarted.of(renamed)).isEqualTo("ja")
        assertThat(restarted.original(renamed, hash)).isEqualTo(released)

        // changed once more, the services still know the first one
        restarted.heard(renamed, "ja")
        restarted.write(renamed)
        assertThat(restarted.original(renamed, OpenSubtitlesHash.of(renamed)!!)).isEqualTo(released)
    }

    @Test
    fun `should know the language of a video which can't be tagged`() {
        val languages = languages({ _, _ -> error("read only") })

        languages.heard(video, "de")
        assertThat(languages.write(video)).isTrue()

        assertThat(languages.of(video)).isEqualTo("de")
        assertThat(languages.of(File(library, "gone.mkv"))).isNull()
        assertThat(languages.original(video, "0000000000000000")).isNull()
    }

    @Test
    fun `should read the note in the video when the database is lost`() {
        val note = VideoNote("ja", "large-v3-turbo", "de5b6c81061e89f8", 4711)
        val languages = SpokenLanguages(store, { it.run() }, readNote = { note })

        assertThat(languages.speaksOther(video, listOf("de"))).isEqualTo("ja")
        assertThat(languages.speaksOther(video, listOf("ja"))).isNull()
        assertThat(languages.original(video, "0")).isEqualTo(SpokenLanguages.Original("de5b6c81061e89f8", 4711))
        assertThat(languages.note(video)).isEqualTo(note)
    }

    @Test
    fun `should not take the language of a tagged second track for the one of the first`() {
        val languages = SpokenLanguages(store, { it.run() }, track = { _, wanted -> if ("ja" in wanted) 1 else 0 })
        var isKept = true

        languages.heard(video, "ja", wanted = listOf("ja")) { isKept = it }

        assertThat(isKept).isFalse()
        assertThat(languages.of(video)).isNull()
    }

    @Test
    fun `should leave the video as it is if boat ends while it is copied, and know it by its new hash before the swap`() {
        val before = video.readBytes()
        val guard = ShutdownGuard()
        val ending = languages({ part, language -> guard.terminate(); change(part, language) }, guard)
        ending.heard(video, "ja")

        assertThat(ending.write(video)).isFalse()
        assertThat(video.readBytes()).isEqualTo(before)
        assertThat(library.list()).containsExactly("Kebi.mkv")
        assertThat(guard.isBusy).isFalse()

        var copy = ""
        val languages = languages({ part, language -> change(part, language).also { copy = OpenSubtitlesHash.of(part)!! } })
        val seen = mutableListOf<Boolean>()
        store.onSave = { if (it.id == copy) seen += video.readBytes().contentEquals(before) }
        assertThat(languages.write(video)).isTrue()
        assertThat(seen.first()).isTrue()
        assertThat(OpenSubtitlesHash.of(video)).isEqualTo(copy)
    }

    @Test
    fun `should write the language and the note into a real video by a copy, once`() {
        assumeTrue(listOf("ffmpeg" to "-version", "mkvpropedit" to "--version").all { (tool, version) -> MediaTool.run(listOf(tool, version))?.exit == 0 }, "ffmpeg or mkvpropedit is not installed")
        listOf("mkv", "mp4", "mov").forEach { extension ->
            val file = File(library, "Dobi.$extension")
            MediaTool.run(listOf("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:d=10", "-f", "lavfi", "-i", "anoisesrc=d=10", "-shortest", "-c:a", "aac", file.path))
            val link = File(library, "link.$extension").also { Files.createLink(it.toPath(), file.toPath()) }
            val released = SpokenLanguages.Original(OpenSubtitlesHash.of(file)!!, file.length())
            val bytes = file.readBytes()
            val languages = SpokenLanguages(store, { it.run() }, label = VideoLabeler()::label, readNote = VideoNotes()::read)
            languages.heard(file, "ja", "large-v3-turbo")

            assertThat(languages.write(file)).isTrue()

            // the old file wasn't touched
            assertThat(link.readBytes()).isEqualTo(bytes)
            assertThat(SubtitleEmbedder().streams(file)!!.tracks.map { it.type to it.language }).containsExactly("video" to null, "audio" to "ja")
            assertThat(languages.original(file, OpenSubtitlesHash.of(file)!!)).isEqualTo(released)
            if (extension == "mkv") assertThat(VideoNotes().read(file)).isEqualTo(VideoNote("ja", "large-v3-turbo", released.hash, released.size))
            // nothing left to write: not copied again
            val written = Files.getAttribute(file.toPath(), "unix:ino")
            assertThat(languages.write(file)).isTrue()
            assertThat(Files.getAttribute(file.toPath(), "unix:ino")).isEqualTo(written)
        }
        assertThat(library.list()).noneMatch { it.endsWith(VideoReplacement.PART) }
    }

    @Test
    fun `should keep a language for the video as it is now if only boat changed it since it was heard`() {
        val source = SpokenLanguages.Original(OpenSubtitlesHash.of(video)!!, video.length())
        val languages = SpokenLanguages(store, { it.run() })
        languages.replace(video) { video.apply { writeBytes("subtitle".toByteArray() + readBytes()) } }

        languages.heard(video, "ja", source = source)

        assertThat(languages.of(video)).isEqualTo("ja")
        assertThat(languages.original(video, OpenSubtitlesHash.of(video)!!)).isEqualTo(source)
        assertThat(store.records[source.hash]?.language).isEqualTo("ja")
    }
}

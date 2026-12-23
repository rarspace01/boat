package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class SubtitleEmbeddingTest {

    @TempDir
    lateinit var library: File

    private class Store : SubtitleEmbedStore {
        val records = LinkedHashMap<String, SubtitleEmbedRecord>()
        override fun records() = records.values.toList()
        override fun save(record: SubtitleEmbedRecord) { records[record.id] = record }
        override fun delete(id: String) { records.remove(id) }
    }

    private val store = Store()
    private val spokenStore = InMemorySpokenLanguageStore()
    private val notes = VideoNotes()
    private val spoken = SpokenLanguages(spokenStore, { it.run() }, AudioLanguageTag()::write, writeNote = notes::write, readNote = notes::read)
    private val srt = "1\n00:00:00,500 --> 00:00:01,500\nこんにちは\n"

    private fun embedding(
        isEnabled: Boolean = true,
        embed: (File, File, String, Boolean, VideoNote?, (File) -> Boolean) -> SubtitleEmbedder.Result = SubtitleEmbedder()::embed,
    ) = SubtitleEmbedding(store, { library }, { isEnabled }, { it.run() }, spoken, embed)

    private fun assumeTools() = assumeTrue(
        listOf("ffmpeg" to "-version", "mkvmerge" to "--version").all { (tool, version) -> MediaTool.run(listOf(tool, version))?.exit == 0 },
        "ffmpeg or mkvmerge is not installed",
    )

    private fun make(name: String, vararg options: String) = File(library, "Movies/Kebi/$name").also { video ->
        video.parentFile.mkdirs()
        val answer = MediaTool.run(listOf("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:d=15", "-f", "lavfi", "-i", "anoisesrc=d=15", "-shortest") + options + video.path)
        assertThat(answer!!.output).isEmpty()
    }

    private fun subtitle(name: String, text: String = srt) = File(library, "Movies/Kebi/$name").apply { parentFile.mkdirs(); writeText(text) }

    /** The pictures and the sound, each on its own: how they are interleaved may change. */
    private fun content(video: File) = listOf("0:v", "0:a").joinToString("\n") {
        MediaTool.run(listOf("ffmpeg", "-v", "error", "-i", video.path, "-map", it, "-f", "md5", "-"))!!.output
    }

    private fun shouldEmbed(name: String, expected: String, vararg options: String) {
        assumeTools()
        val video = make(name, *options)
        val released = SpokenLanguages.Original(OpenSubtitlesHash.of(video)!!, video.length())
        val before = content(video)
        spoken.heard(video, "ja", "large-v3-turbo")
        val file = subtitle("Kebi.ja.srt")

        val embedding = embedding()
        embedding.written("Movies/Kebi/$name", "Kebi.ja.srt", "ja")

        assertThat(embedding.failed()).isEmpty()
        assertThat(file).doesNotExist()
        val result = File(library, "Movies/Kebi/$expected")
        assertThat(result.parentFile.list()).containsExactly(expected)
        val streams = SubtitleEmbedder().streams(result)!!
        assertThat(streams.tracks.map { it.type to it.language }).containsExactly("video" to null, "audio" to "ja", "subtitle" to "ja")
        assertThat(content(result)).isEqualTo(before).startsWith("MD5=")
        // without the database as well
        val note = VideoNote("ja", "large-v3-turbo", released.hash, released.size)
        assertThat(notes.read(result)).isEqualTo(note)
        assertThat(spoken.original(result, OpenSubtitlesHash.of(result)!!)).isEqualTo(released)
        assertThat(spokenStore.records[OpenSubtitlesHash.of(result)!!]?.language).isEqualTo("ja")
        assertThat(store.records).isEmpty()
    }

    @Test
    fun `should put a subtitle into a mkv`() = shouldEmbed("Kebi.mkv", "Kebi.mkv", "-c:a", "aac")

    @Test
    fun `should put a subtitle into a mp4`() {
        shouldEmbed("Kebi.mp4", "Kebi.mp4", "-c:a", "aac", "-metadata", "comment=mine")
        assertThat(SubtitleEmbedder().streams(File(library, "Movies/Kebi/Kebi.mp4"))!!.comment).startsWith("mine [boat: spoken=ja; by=whisper large-v3-turbo; ")
    }

    @Test
    fun `should make a mkv of an avi`() = shouldEmbed("Kebi.avi", "Kebi.mkv", "-c:v", "mpeg4", "-bf", "2", "-c:a", "libmp3lame")

    @Test
    fun `should put the second subtitle of an avi into the mkv made of it`() {
        assumeTools()
        make("Kebi.avi", "-c:v", "mpeg4", "-c:a", "libmp3lame")
        subtitle("Kebi.ja.srt")
        subtitle("Kebi.de.sdh.srt")
        embedding().written("Movies/Kebi/Kebi.avi", "Kebi.ja.srt", "ja")
        embedding().written("Movies/Kebi/Kebi.avi", "Kebi.de.sdh.srt", "de")

        assertThat(File(library, "Movies/Kebi").list()).containsExactly("Kebi.mkv")
        assertThat(SubtitleEmbedder().streams(File(library, "Movies/Kebi/Kebi.mkv"))!!.tracks.mapNotNull { it.language }).containsExactly("ja", "de")
    }

    @Test
    fun `should leave the video and the subtitle alone if anything is wrong`() {
        assumeTools()
        val broken = File(library, "Movies/Kebi/Broken.mkv").apply { parentFile.mkdirs(); writeText("no video") }
        val avi = make("Kebi.avi", "-c:v", "mpeg4", "-c:a", "libmp3lame")
        val other = File(library, "Movies/Kebi/Kebi.mkv").apply { writeText("another one") }
        val latin = make("Latin.mp4", "-c:a", "aac")
        val sizes = listOf(broken, avi, other, latin).map { it.length() }
        listOf("Broken.ja.srt", "Kebi.ja.srt").forEach { subtitle(it) }
        File(library, "Movies/Kebi/Latin.de.srt").writeBytes("1\n00:00:01,000 --> 00:00:02,000\nschön\n".toByteArray(Charsets.ISO_8859_1))
        val embedding = embedding()

        embedding.written("Movies/Kebi/Broken.mkv", "Broken.ja.srt", "ja")
        embedding.written("Movies/Kebi/Kebi.avi", "Kebi.ja.srt", "ja")
        embedding.written("Movies/Kebi/Latin.mp4", "Latin.de.srt", "de")

        assertThat(embedding.failed().map { it.problem }).containsExactly("ffprobe can't read the video", "Kebi.mkv is there already", "the subtitle is not UTF-8")
        assertThat(listOf(broken, avi, other, latin).map { it.length() }).isEqualTo(sizes)
        assertThat(library.walk().filter { it.isFile }.toList()).hasSize(7)
    }

    @Test
    fun `should only take what it can and only if it is turned on`() {
        val asked = mutableListOf<String>()
        val embed = { video: File, _: File, _: String, _: Boolean, _: VideoNote?, _: (File) -> Boolean -> asked += video.name; SubtitleEmbedder.Result.Failed("no") }
        File(library, "Movies/Kebi").mkdirs()
        File(library, "Movies/Kebi/Kebi.mkv").writeText("video")
        subtitle("Kebi.ja.srt")

        embedding(isEnabled = false, embed = embed).written("Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja")
        embedding(embed = embed).written("Movies/Kebi/Kebi.mkv", "Kebi.ja.ass", "ja")
        embedding(embed = embed).written("Movies/Kebi/Kebi.ts", "Kebi.ja.srt", "ja")
        assertThat(asked).isEmpty()

        val embedding = embedding(embed = embed)
        embedding.written("Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja")
        embedding.start()
        assertThat(asked).hasSize(1)
        embedding.retryFailed()
        assertThat(asked).hasSize(2)
        assertThat(File(library, "Movies/Kebi/Kebi.ja.srt")).exists()
    }

    @Test
    fun `should see what is lost`() {
        fun track(type: String, language: String? = null, dolbyVision: Boolean = false) = SubtitleEmbedder.Track(type, "x", null, null, null, language, dolbyVision)
        val before = SubtitleEmbedder.Streams(listOf(track("video", dolbyVision = true), track("audio", "de"), track("audio", "ja")), 3, 100.0, null)
        fun after(vararg tracks: SubtitleEmbedder.Track, chapters: Int = 3, seconds: Double? = 100.0) =
            SubtitleEmbedder.difference(before, SubtitleEmbedder.Streams(tracks.toList(), chapters, seconds, null), "ja")
        val all = before.tracks.toTypedArray()
        val subtitle = track("subtitle", "ja")

        assertThat(after(*all, subtitle)).isNull()
        assertThat(after(*all, subtitle, seconds = 160.0)).isNull()
        assertThat(after(*all)).isEqualTo("it has no subtitle in ja")
        assertThat(after(all[0], all[1], subtitle)).startsWith("the tracks")
        assertThat(after(track("video"), all[1], all[2], subtitle)).startsWith("the tracks")
        assertThat(after(*all, subtitle, chapters = 0)).isEqualTo("0 chapters instead of 3")
        assertThat(after(*all, subtitle, seconds = 50.0)).isEqualTo("50.0 s instead of 100.0 s")
    }

    @Test
    fun `should have the original hash in the new file before the old one goes`() {
        assumeTools()
        val note = VideoNote("ja", "large-v3-turbo", "de5b6c81061e89f8", 4711)
        listOf("Kebi.avi", "Dobi.mkv").forEach { name ->
            val video = make(name, "-c:v", "mpeg4", "-c:a", "libmp3lame")
            var wasThere = false
            val embedder = SubtitleEmbedder(putNote = { part, it -> wasThere = video.isFile && part != video; notes.put(part, it) })

            // nothing is written after the embedder, as if boat was stopped right then
            val result = embedder.embed(video, subtitle("s.srt"), "ja", false, note) as SubtitleEmbedder.Result.Embedded

            assertThat(wasThere).isTrue()
            assertThat(notes.read(result.video)).isEqualTo(note)
        }
    }

    @Test
    fun `should keep the avi if the original hash can't be written`() {
        assumeTools()
        val avi = make("Kebi.avi", "-c:v", "mpeg4", "-c:a", "libmp3lame")

        val result = SubtitleEmbedder(putNote = { _, _ -> false }).embed(avi, subtitle("Kebi.ja.srt"), "ja", false, VideoNote(null, null, "de5b6c81061e89f8", 4711))

        assertThat(result).isInstanceOf(SubtitleEmbedder.Result.Failed::class.java)
        assertThat(avi.parentFile.list()).containsExactlyInAnyOrder("Kebi.avi", "Kebi.ja.srt")
    }

    @Test
    fun `should go on with the others if a video can't be read`() {
        listOf("Broken", "Kebi").forEach { File(library, "Movies/Kebi/$it.mkv").apply { parentFile.mkdirs(); writeText("video") }; subtitle("$it.ja.srt") }
        val languages = SpokenLanguages(spokenStore, { it.run() }, { _, _ -> false }, { if (it.name == "Broken.mkv") throw java.io.IOException("Input/output error") else "h" })
        val waiting = mutableListOf<Runnable>()
        val embedding = SubtitleEmbedding(store, { library }, { true }, { waiting += it }, languages, { video, _, _, _, _, _ -> SubtitleEmbedder.Result.Embedded(video) })
        embedding.written("Movies/Kebi/Broken.mkv", "Broken.ja.srt", "ja")
        embedding.written("Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja")

        waiting.single().run()

        assertThat(embedding.failed().map { it.subtitle to it.problem }).containsExactly("Broken.ja.srt" to "the video can't be read: Input/output error")
        assertThat(embedding.embeddedSinceStart).isEqualTo(1)
        assertThat(embedding.waiting).isZero()
        assertThat(File(library, "Movies/Kebi/Broken.ja.srt")).exists()
    }
}

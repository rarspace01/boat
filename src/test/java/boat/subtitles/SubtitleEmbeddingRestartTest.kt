package boat.subtitles

import boat.core.ShutdownGuard
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

/**
 * boat is stopped wherever it can be: the files and the records are copied at each change of a record, and another boat goes on
 * with each of the copies.
 */
internal class SubtitleEmbeddingRestartTest {

    @TempDir
    lateinit var folder: File

    private class Records(var onChange: (String) -> Unit = {}) {
        val embeds = LinkedHashMap<String, SubtitleEmbedRecord>()
        val languages = LinkedHashMap<String, SpokenLanguageRecord>()

        fun copy() = Records().also { it.embeds += embeds; it.languages += languages }

        val embedStore = object : SubtitleEmbedStore {
            override fun records() = embeds.values.toList()
            override fun save(record: SubtitleEmbedRecord) {
                embeds[record.id] = record
                onChange(if (record.isEmbedded) "embedded" else if (record.newHash != null) "swap" else "saved")
            }
            override fun delete(id: String) { onChange("done"); embeds.remove(id); onChange("deleted") }
        }
        val languageStore = object : SpokenLanguageStore {
            override fun records() = languages.values.toList()
            override fun save(record: SpokenLanguageRecord) { languages[record.id] = record; onChange("language") }
        }
    }

    private class Stop(val at: String, val library: File, val records: Records)

    private val notes = VideoNotes()
    private val srt = "1\n00:00:00,500 --> 00:00:01,500\nこんにちは\n"

    private fun boat(library: File, records: Records, guard: ShutdownGuard = ShutdownGuard()): SubtitleEmbedding {
        val spoken = SpokenLanguages(records.languageStore, { it.run() }, AudioLanguageTag()::write, writeNote = notes::write, readNote = notes::read, guard = guard)
        return SubtitleEmbedding(records.embedStore, { library }, { true }, { it.run() }, spoken, SubtitleEmbedder()::embed, guard = guard)
    }

    private fun make(name: String, vararg options: String): File {
        assumeTrue(listOf("ffmpeg" to "-version", "mkvmerge" to "--version").all { (tool, version) -> MediaTool.run(listOf(tool, version))?.exit == 0 }, "ffmpeg or mkvmerge is not installed")
        return File(folder, "library/Movies/Kebi/$name").also { video ->
            video.parentFile.mkdirs()
            MediaTool.run(listOf("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:d=10", "-f", "lavfi", "-i", "anoisesrc=d=10", "-shortest") + options + video.path)
            File(video.parentFile, "Kebi.ja.srt").writeText(srt)
        }
    }

    private fun shouldGoOn(name: String, expected: String, vararg options: String) {
        val video = make(name, *options)
        val hash = OpenSubtitlesHash.of(video)!!
        val library = File(folder, "library")
        val stops = mutableListOf<Stop>()
        val records = Records()
        records.onChange = { at ->
            val copy = File(folder, "stop${stops.size}")
            library.copyRecursively(copy)
            stops += Stop(at, copy, records.copy())
        }
        boat(library, records).written("Movies/Kebi/$name", "Kebi.ja.srt", "ja")
        assertThat(stops.map { it.at }).contains("saved", "swap", "embedded", "language", "done")

        // and right after the new video took the place of the old one, for an avi before that one is deleted
        val swap = stops.single { it.at == "swap" }
        val swapped = File(folder, "swapped").also { swap.library.copyRecursively(it) }
        File(swapped, "Movies/Kebi/$name${SubtitleEmbedder.PART}").let { part ->
            val target = File(swapped, "Movies/Kebi/$expected")
            if (name == expected) target.delete()
            assertThat(part.renameTo(target)).isTrue()
        }
        stops += Stop("swapped", swapped, swap.records.copy())

        stops.forEach { stop ->
            boat(stop.library, stop.records).start()

            val after = File(stop.library, "Movies/Kebi")
            assertThat(after.list()).describedAs(stop.at).containsExactly(expected)
            val now = File(after, expected)
            assertThat(SubtitleEmbedder().streams(now)!!.tracks.filter { it.type == "subtitle" }).describedAs(stop.at).hasSize(1)
            assertThat(stop.records.embeds).describedAs(stop.at).isEmpty()
            assertThat(notes.read(now)?.hash).describedAs(stop.at).isEqualTo(hash)
            val spoken = SpokenLanguages(stop.records.languageStore, { it.run() }, { _, _ -> false })
            assertThat(spoken.original(now, OpenSubtitlesHash.of(now)!!)?.hash).describedAs(stop.at).isEqualTo(hash)
        }
    }

    @Test
    fun `should go on with a mkv wherever it was stopped`() = shouldGoOn("Kebi.mkv", "Kebi.mkv", "-c:a", "aac")

    @Test
    fun `should go on with a mp4 wherever it was stopped`() = shouldGoOn("Kebi.mp4", "Kebi.mp4", "-c:a", "aac")

    @Test
    fun `should go on with an avi wherever it was stopped`() = shouldGoOn("Kebi.avi", "Kebi.mkv", "-c:v", "mpeg4", "-c:a", "libmp3lame")

    @Test
    fun `should put a subtitle into its video which was written right before the stop`() {
        val video = make("Kebi.mkv", "-c:a", "aac")
        val library = File(folder, "library")
        val subtitle = File(video.parentFile, "Kebi.ja.srt").apply { delete() }
        val records = Records()
        val stopped = boat(library, records)
        stopped.writing("Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja") { subtitle.apply { writeText(srt) } }
        // not before its writer is done
        stopped.start()
        assertThat(subtitle).exists()
        // this one wasn't written any more
        records.embedStore.save(SubtitleEmbedRecord("Movies/Kebi/Kebi.de.srt", "Movies/Kebi/Kebi.mkv", "Kebi.de.srt", "de", 1, isWritten = false))
        val part = File(video.parentFile, "Kebi.de.srt.part").apply { writeText("half") }

        val transcriptions = InMemoryTranscriptionStore()
        val before = TranscriptionService(transcriptions, { library }, { true }, Instant::now)
        before.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))
        before.claim("anna/pc")
        val service = TranscriptionService(transcriptions, { library }, { true }, Instant::now)
        val next = boat(library, records)
        next.onRecovered += { service.recovered(it.video, it.subtitle, it.language) }
        next.start()

        assertThat(video.parentFile.list()).containsExactly("Kebi.mkv")
        assertThat(part).doesNotExist()
        assertThat(records.embeds).isEmpty()
        assertThat(SubtitleEmbedder().streams(video)!!.tracks.filter { it.type == "subtitle" }.map { it.language }).containsExactly("ja")
        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.DONE)
    }

    @Test
    fun `should forget a subtitle which can't be written`() {
        val records = Records()
        File(folder, "library").mkdirs()
        assertThat(boat(File(folder, "library"), records).writing("Kebi.mkv", "Kebi.ja.srt", "ja") { null }).isNull()
        assertThat(records.embeds).isEmpty()
    }

    @Test
    fun `should change nothing while boat ends and go on afterwards`() {
        val video = make("Kebi.mkv", "-c:a", "aac")
        val size = video.length()
        val library = File(folder, "library")
        val records = Records()
        val closed = ShutdownGuard().apply { close() }
        boat(library, records, closed).written("Movies/Kebi/Kebi.mkv", "Kebi.ja.srt", "ja")
        assertThat(records.embeds.values.single().problem).isNull()

        // the end comes while the copy is written
        val guard = ShutdownGuard()
        val spoken = SpokenLanguages(records.languageStore, { it.run() }, { _, _ -> true }, guard = guard)
        SubtitleEmbedding(records.embedStore, { library }, { true }, { it.run() }, spoken, { file, subtitle, language, hearingImpaired, note, beforeSwap ->
            SubtitleEmbedder().embed(file, subtitle, language, hearingImpaired, note) { guard.terminate(); beforeSwap(it) }
        }, guard = guard).start()

        assertThat(video.length()).isEqualTo(size)
        assertThat(video.parentFile.list()).containsExactlyInAnyOrder("Kebi.mkv", "Kebi.ja.srt")
        assertThat(records.embeds.values.single().problem).isNull()
        assertThat(guard.isBusy).isFalse()

        boat(library, records).start()
        assertThat(video.parentFile.list()).containsExactly("Kebi.mkv")
    }
}

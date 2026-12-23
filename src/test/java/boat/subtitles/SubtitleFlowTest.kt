package boat.subtitles

import boat.media.MediaType
import boat.reencode.AnalysedFile
import boat.reencode.AudioStream
import boat.reencode.MediaStreams
import boat.reencode.ReencodeAnalysisService
import boat.reencode.SubtitleStream
import boat.rename.SubtitleLanguageDetectorTest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SubtitleFlowTest {

    @TempDir
    lateinit var library: File

    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private val lookups: SubtitleLookupService = mockk(relaxed = true)
    private val downloads: SubtitleDownloadService = mockk<SubtitleDownloadService>(relaxed = true).also { mock ->
        every { mock.canFetch(any()) } returns true
        every { mock.canSync } returns true
        every { mock.downloaded(any()) } returns emptyList()
        every { mock.queuedLanguages() } returns emptyMap()
        every { mock.enqueue(any(), any(), any()) } answers { firstArg<List<String>>().size }
    }
    private val transcriptions by lazy { TranscriptionService(InMemoryTranscriptionStore(), { library }, { true }, Instant::now) }
    private val spoken = SpokenLanguages(InMemorySpokenLanguageStore(), { it.run() }, { _, _ -> false })
    private val originals = mutableMapOf("{tvdb-1}" to "ja", "{tmdb-2}" to "de")
    private val lookedUp = mutableMapOf<String, List<String>>()
    /** What a lookup finds, null: it gets no answer. */
    private var found: (String, String) -> List<SubtitleMatch>? = { _, _ -> emptyList() }

    private val flow by lazy {
        SubtitleFlow(analysis, lookups, downloads, transcriptions, spoken, { id, type -> originals[id].takeIf { (type == MediaType.Movie) == path(id).startsWith("Movies") } },
            { library }, { it.run() }, { it.run() }, {})
    }

    private fun path(id: String) = if (id.startsWith("{tmdb")) "Movies" else "Series-Shows"

    private fun match(language: String, hashMatch: Boolean) = mockk<SubtitleMatch>().also {
        every { it.language } returns language
        every { it.hashMatch } returns hashMatch
        every { it.foreignPartsOnly } returns false
    }

    private fun lookup(path: String, languages: List<String>) {
        lookedUp[path] = languages
        val matches = languages.flatMap { found(path, it) ?: return }
        every { lookups.result(path, any()) } returns SubtitleLookupCache.Lookup(1, 1, "hash", languages, 0, matches)
    }

    private fun library(files: Map<String, List<SubtitleStream>?>, subtitleFiles: List<String> = emptyList(), silent: String? = null) {
        val analysed = files.map { (path, subtitles) ->
            File(library, path).apply { parentFile.mkdirs(); writeBytes(ByteArray(200_000) { (it % path.length).toByte() }) }
            val audio = if (path == silent) emptyList() else listOf(AudioStream("aac", 2, 128_000, null))
            AnalysedFile(path, 200_000, subtitles?.let { MediaStreams("h264", 1920, 1080, 1, audio, 2700.0, subtitles = it) })
        }
        every { analysis.analyse(any(), any(), any()) } returns true
        every { analysis.state } returns ReencodeAnalysisService.State.Analysed(Instant.now(), Instant.now(), analysed, true, false, 0, subtitleFiles)
        every { lookups.isConfigured } returns true
        every { lookups.knownHash(any(), any()) } returns null
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { lookups.result(any(), any()) } returns null
        every { lookups.lookup(any(), any<Map<String, List<String>>>()) } answers { secondArg<Map<String, List<String>>>().forEach(::lookup); true }
        every { lookups.lookupNow(any(), any(), any()) } answers { lookup(secondArg(), thirdArg()); true }
    }

    private fun outcome() = (flow.state as SubtitleFlow.State.Done).outcome

    private val episode = "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi S01E0"
    private val movie = "Movies/K/Kebi (2001) {tmdb-2}/Kebi.mkv"

    @Test
    fun `should look up what misses a subtitle in the language it was made in, and download or transcribe it`() {
        library(
            mapOf(
                "${episode}1.mkv" to listOf(SubtitleStream("subrip", "eng")), "${episode}2.mkv" to listOf(SubtitleStream("ass", "jpn")),
                "${episode}3.mkv" to emptyList(), "${episode}4.mkv" to emptyList(), "${episode}5.mkv" to emptyList(),
                movie to emptyList(), "Movies/O/Opave.mkv" to emptyList(), "Movies/S/Silent.mkv" to emptyList(), "Movies/U/Unread.mkv" to null,
            ),
            subtitleFiles = listOf("${episode}5.ja.srt"), silent = "Movies/S/Silent.mkv",
        )
        found = { path, language ->
            when (path) {
                "${episode}1.mkv" -> listOf(match(language, hashMatch = true))
                movie -> listOf(match(language, hashMatch = false))
                "${episode}4.mkv" -> null
                else -> emptyList()
            }
        }

        assertThat(flow.start()).isTrue()

        assertThat(lookedUp).isEqualTo(mapOf(
            "${episode}1.mkv" to listOf("ja"), "${episode}3.mkv" to listOf("ja"), "${episode}4.mkv" to listOf("ja"), movie to listOf("de"), "Movies/O/Opave.mkv" to listOf("en")))
        verify { downloads.enqueue(listOf("${episode}1.mkv"), listOf("ja"), true) }
        verify { downloads.enqueue(listOf(movie), listOf("de"), true) }
        assertThat(transcriptions.firstQueued(9).map { it.relativePath to it.languages }).containsExactlyInAnyOrder("${episode}3.mkv" to listOf("ja"), "Movies/O/Opave.mkv" to listOf("en"))
        assertThat(outcome()).isEqualTo(SubtitleFlow.Outcome(7, 5, mapOf("ja" to 3, "de" to 1, "en" to 1), downloading = 2, transcribing = 2, underway = 0,
            unanswered = 1, without = 0, unknownTitles = 1))

        // once more: what is queued stays queued
        // the episode was an avi when it was queued
        every { downloads.queuedLanguages() } returns mapOf(movie to setOf("en", "de"), "${episode}1.avi" to setOf("ja"))
        lookedUp.clear()
        flow.start()
        assertThat(lookedUp.keys).containsExactly("${episode}4.mkv")
        assertThat(outcome().underway).isEqualTo(4)
        assertThat(outcome().transcribing).isZero()
    }

    @Test
    fun `should follow a video into the language it turns out to speak, once`() {
        library(mapOf("${episode}1.mkv" to emptyList(), "${episode}2.mkv" to emptyList(), "${episode}3.mkv" to listOf(SubtitleStream("subrip", "ger"))))
        flow.start()
        found = { path, language -> if (path == "${episode}1.mkv" && language == "de") listOf(match("de", hashMatch = true)) else emptyList() }

        repeat(3) { transcriptions.skip(transcriptions.claim("anna/pc")!!.id, "anna/pc", "de", probability = 0.95) }

        // the first has one to download, the second is transcribed, the third has a German track
        verify(exactly = 1) { downloads.enqueue(any(), any(), any()) }
        verify { downloads.enqueue(listOf("${episode}1.mkv"), listOf("de"), true) }
        assertThat(transcriptions.firstQueued(9).map { it.relativePath to it.languages }).containsExactly("${episode}2.mkv" to listOf("de"))

        // the next run knows what was heard
        lookedUp.clear()
        flow.start()
        assertThat(lookedUp).isEqualTo(mapOf("${episode}1.mkv" to listOf("de")))
    }

    @Test
    fun `should leave out a video without speech and one whose subtitle didn't fit twice`() {
        library(mapOf("${episode}1.mkv" to emptyList(), "${episode}2.mkv" to emptyList()))
        flow.start()
        transcriptions.skip(transcriptions.claim("anna/pc")!!.id, "anna/pc", null)
        assertThat(transcriptions.clear()).isEqualTo(1)
        found = { _, language -> listOf(match(language, hashMatch = false)) }
        every { downloads.downloaded("${episode}2.mkv") } returns listOf(SubtitleDownloadQueue.Downloaded("ja", "", 1, 0.1, "fits only 10 %"))

        flow.start()

        assertThat(outcome().without).isEqualTo(1)
        assertThat(outcome().downloading).isZero()
        assertThat(transcriptions.firstQueued(9).map { it.relativePath }).containsExactly("${episode}2.mkv")
    }

    @Test
    fun `should not take English for everything when nobody told the languages`() {
        library((1..6).associate { "Series-Shows/D/Dobi {tvdb-10$it}/Dobi S01E01.mkv" to emptyList() })

        flow.start()

        assertThat((flow.state as SubtitleFlow.State.Failed).reason).contains("neither TMDB nor TVDB")
        assertThat(lookedUp).isEmpty()
        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isZero()
    }

    @Test
    fun `should tell the language of a subtitle without one by its text and leave its name alone`() {
        val names = (1..3).map { "$episode$it" }
        library(names.associate { "$it.mkv" to emptyList() }, subtitleFiles = names.map { "$it.srt" })
        val texts = listOf(SubtitleLanguageDetectorTest.JAPANESE, SubtitleLanguageDetectorTest.GERMAN, "too short").map(SubtitleLanguageDetectorTest::srt)
        names.zip(texts).forEach { (name, text) -> File(library, "$name.srt").writeText(text) }

        flow.start()

        // Japanese has one, German doesn't count for it, one which isn't clear does
        assertThat(lookedUp.keys).containsExactly("${names[1]}.mkv")
        names.zip(texts).forEach { (name, text) -> assertThat(File(library, "$name.srt")).hasContent(text) }

        // it speaks German, which it has a subtitle in, also after boat wrote that into the video
        File(library, "${names[1]}.mkv").appendText("language")
        lookedUp.clear()
        transcriptions.skip(transcriptions.claim("anna/pc")!!.id, "anna/pc", "de", probability = 0.95)
        assertThat(lookedUp).isEmpty()
        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isZero()
    }

    private class Store(var record: SubtitleFlowRecord? = null) : SubtitleFlowStore {
        override fun unfinished() = record
        override fun save(record: SubtitleFlowRecord) { this.record = record }
        override fun delete() { record = null }
    }

    private fun flow(store: Store, executor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() }) =
        SubtitleFlow(analysis, lookups, downloads, transcriptions, spoken, { _, _ -> null }, { library }, executor, { it.run() }, {}, store)

    @Test
    fun `should go on with a run boat was stopped in`() {
        library(mapOf("${episode}1.mkv" to emptyList()))
        val store = Store()
        // stopped before it got anywhere
        flow(store) { }.start()
        assertThat(store.record).isNotNull()

        val next = flow(store)
        next.resume()
        assertThat(next.state).isInstanceOf(SubtitleFlow.State.Done::class.java)
        assertThat(transcriptions.firstQueued(9)).hasSize(1)
        assertThat(store.record).isNull()

        // nothing to go on with
        val idle = flow(store)
        idle.resume()
        assertThat(idle.state).isEqualTo(SubtitleFlow.State.Idle)
    }

    @Test
    fun `should keep a run which fails as boat ends, and give up one which never gets through`() {
        library(mapOf("${episode}1.mkv" to emptyList()))
        val store = Store()
        val ending = flow(store)
        every { analysis.analyse(any(), any(), any()) } answers { ending.terminate(); error("closed") }
        ending.start()
        assertThat(store.record).isNotNull()

        repeat(5) { flow(store) { }.resume() }
        assertThat(store.record!!.restarts).isEqualTo(5)
        val last = flow(store)
        last.resume()
        assertThat(last.state).isEqualTo(SubtitleFlow.State.Idle)
        assertThat(store.record).isNull()
    }
}

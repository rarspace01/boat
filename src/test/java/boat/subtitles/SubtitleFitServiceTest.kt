package boat.subtitles

import boat.subtitles.SubtitleFitService.Verdict
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

internal class SubtitleFitServiceTest {

    @TempDir
    lateinit var base: File

    private val library by lazy { File(base, "library").apply { mkdirs() } }
    private val store = InMemorySubtitleFitStore()
    private val waiting = ArrayDeque<Runnable>()
    private val srt = "1\n00:00:01,000 --> 00:00:29,000\nHello\n\n2\n00:01:39,000 --> 00:01:40,000\nWorld\n"

    /** Logs what the subtitle itself says ("score offset scale" in its last line), and which subtitles were checked. */
    private val command by lazy {
        File(base, "ffsubsync").apply {
            writeText(
                """
                #!/bin/sh
                if [ "${'$'}1" = "--version" ]; then exit 0; fi
                echo "${'$'}3" >> "${File(base, "calls").absolutePath}"
                cp "${'$'}3" "${'$'}5"
                set -- ${'$'}(tail -n 1 "${'$'}3")
                if [ "${'$'}1" = "broken" ]; then echo "no speech found"; exit 1; fi
                echo "total of speech segments: 2900"; echo "score: ${'$'}1"; echo "offset seconds: ${'$'}2"; echo "framerate scale factor: ${'$'}3"
                """.trimIndent() + "\n"
            )
            setExecutable(true)
        }.absolutePath
    }

    private fun service(command: String = this.command) =
        SubtitleFitService(store, SubtitleSync(command, 1) { 100.0 }, { library }, { 0.5 }, { waiting += it }, { Instant.ofEpochMilli(1000) })

    private fun runAll() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }

    private fun file(path: String, text: String = "") = File(library, path).apply { parentFile.mkdirs(); writeText(text) }
    private fun subtitle(path: String, result: String) = file(path, "$srt\n$result")
    private fun calls() = File(base, "calls").takeIf { it.exists() }?.readLines().orEmpty().map { File(it).name }

    @Test
    fun `should tell the good subtitles from the shifted and the poor ones and change nothing`() {
        file("Series-Shows/D/Dobi/Dobi.S01E01.mkv")
        file("Movies/K/Kebi.mkv"); subtitle("Movies/K/Kebi.en.srt", "0 0 1.000")
        val results = mapOf(
            "en" to "9900 0.060 1.000", "de" to "9900 -7.940 1.000", "fr" to "9900 0.060 0.959", "es" to "1600 2.2 0.999", "it" to "broken",
        )
        results.forEach { (language, result) -> subtitle("Series-Shows/D/Dobi/Dobi.S01E01.$language.srt", result) }
        subtitle("Series-Shows/D/Dobi/Dobi.S01E01.en.forced.srt", "0 0 1.000")
        file("Series-Shows/D/Dobi/Dobi.S01E01.nl.ass")
        val before = library.walk().filter { it.isFile }.associate { it to it.readText() }
        val service = service()

        assertThat(service.check("Series-Shows/D/Dobi")).isTrue()
        runAll()

        assertThat(service.checked().map { it.id.removeSuffix(".srt").takeLast(2) to service.verdict(it) }).containsExactly(
            "es" to Verdict.POOR, "de" to Verdict.SHIFTED, "fr" to Verdict.SHIFTED, "en" to Verdict.GOOD, "it" to Verdict.FAILED,
        )
        assertThat(service.checked().last().problem).contains("no speech found")
        assertThat(service.checked("Movies")).isEmpty()
        assertThat(service.isRunning).isFalse()
        assertThat(library.walk().filter { it.isFile }.associate { it to it.readText() }).isEqualTo(before)
    }

    @Test
    fun `should only check again what changed or failed`() {
        listOf("A", "B", "C").forEach { file("Movies/K/$it.mkv") }
        subtitle("Movies/K/A.en.srt", "9900 0 1.000")
        val changed = subtitle("Movies/K/B.en.srt", "9900 0 1.000")
        val gone = subtitle("Movies/K/B.de.srt", "9900 0 1.000")
        subtitle("Movies/K/C.en.srt", "broken")
        service().check("Movies/K")
        runAll()
        File(base, "calls").delete()
        changed.appendText(" ")
        gone.delete()

        val restarted = service()
        restarted.check("Movies/K")
        runAll()

        assertThat(calls()).containsExactly("B.en.srt", "C.en.srt")
        assertThat(store.records.keys).containsExactlyInAnyOrder("Movies/K/A.en.srt", "Movies/K/B.en.srt", "Movies/K/C.en.srt")
    }

    @Test
    fun `should go on after a restart and wait while the library isn't mounted`() {
        file("Movies/K/A.mkv"); subtitle("Movies/K/A.en.srt", "9900 0 1.000")
        service().check("Movies/K")
        waiting.removeFirst().run()
        waiting.clear()
        val mounted = File(base, "elsewhere")
        library.renameTo(mounted)
        library.mkdirs()

        val restarted = service()
        restarted.resume()
        runAll()
        assertThat(restarted.queued).isEqualTo(1)
        assertThat(restarted.message).contains("mounted")

        library.delete()
        mounted.renameTo(library)
        restarted.resume()
        runAll()
        assertThat(restarted.queued).isZero()
        assertThat(restarted.checked()).hasSize(1)
    }

    @Test
    fun `should forget what waits when stopped and keep the results`() {
        listOf("A", "B").forEach { file("Movies/$it/$it.mkv"); subtitle("Movies/$it/$it.en.srt", "9900 0 1.000") }
        val service = service()
        service.check("Movies/A")
        runAll()
        service.check("Movies/B")
        waiting.removeFirst().run()

        service.stop()
        runAll()

        assertThat(service.queued).isZero()
        assertThat(store.records.keys).containsExactly("Movies/A/A.en.srt")
    }

    @Test
    fun `should not start without ffsubsync or for a folder which isn't there`() {
        assertThat(service().check("Movies/None")).isFalse()
        file("Movies/A.mkv")
        val without = service(File(base, "none").absolutePath)
        assertThat(without.check("Movies")).isFalse()
        assertThat(without.notConfiguredReason).contains("ffsubsync")
        assertThat(waiting).isEmpty()
    }
}

internal class InMemorySubtitleFitStore : SubtitleFitStore {
    val records = LinkedHashMap<String, SubtitleFitRecord>()
    override fun records(): List<SubtitleFitRecord> = records.values.toList()
    override fun save(records: List<SubtitleFitRecord>) = records.forEach { this.records[it.id] = it }
    override fun delete(ids: Collection<String>) = ids.forEach { records.remove(it) }
}

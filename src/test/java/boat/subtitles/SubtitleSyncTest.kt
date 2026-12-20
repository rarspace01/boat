package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class SubtitleSyncTest {

    @TempDir
    lateinit var base: File

    /** What ffsubsync 0.5.1 logs (rich), shortened. */
    private val log = """
        [12:00:01] INFO     extracting speech segments from reference 'video.mkv'...      ffsubsync.py:123
        [12:00:40] INFO     ...done                                                        ffsubsync.py:130
        [12:00:40] INFO     total of speech segments: 5802.0                          speech_transformers.py:301
        [12:00:41] INFO     score: 9000.000                                                ffsubsync.py:200
        [12:00:41] INFO     offset seconds: -2.430                                         ffsubsync.py:201
        [12:00:41] INFO     framerate scale factor: 1.000                                  ffsubsync.py:202
    """.trimIndent()

    private val srt = """
        1
        00:00:01,000 --> 00:00:04,000
        Hello

        2
        00:01:36,500 --> 00:01:40,000
        World
    """.trimIndent()

    @Test
    fun `should read what ffsubsync tells`() {
        assertThat(SubtitleSync.parse(log)).isEqualTo(SubtitleSync.Alignment(5802.0, 9000.0, -2.43, 1.0))
        assertThat(SubtitleSync.parse("ERROR something")).isNull()
        assertThat(SubtitleSync.cues(srt)).containsExactly(1.0 to 4.0, 96.5 to 100.0)
    }

    @Test
    fun `should tell a fitting subtitle from one of another video`() {
        // 100 s, speech in 30 % of the video and of the subtitle: chance agreement 0.58
        val cues = listOf(0.0 to 29.0, 99.0 to 100.0)
        val alignment = { score: Double -> SubtitleSync.Alignment(3000.0, score, 0.0, 1.0) }

        // all 10000 frames agree
        assertThat(SubtitleSync.fit(alignment(10000.0), 100.0, cues)).isCloseTo(1.0, within(0.001))
        // as often as by chance: 0.58 * 2 - 1
        assertThat(SubtitleSync.fit(alignment(1600.0), 100.0, cues)).isCloseTo(0.0, within(0.001))
        assertThat(SubtitleSync.fit(alignment(-5000.0), 100.0, cues)).isZero()
        assertThat(SubtitleSync.fit(alignment(6000.0), 100.0, cues)).isBetween(0.5, 0.7)
    }

    private fun fakeCommand(exitCode: Int = 0, output: String = log) = fakeFfsubsync(base, output, exitCode)

    @Test
    fun `should run ffsubsync and rate the synced subtitle`() {
        val input = File(base, "in.srt").apply { writeText(srt) }
        val output = File(base, "out.srt")
        val sync = SubtitleSync(fakeCommand(), 1) { 100.0 }

        val result = sync.sync(File(base, "video.mkv"), input, output) as SyncResult.Synced

        assertThat(sync.isAvailable).isTrue()
        assertThat(output.readText()).isEqualTo(srt)
        assertThat(result.offsetSeconds).isEqualTo(-2.43)
        assertThat(result.fit).isBetween(0.0, 1.0)
    }

    @Test
    fun `should tell why a subtitle can't be synced`() {
        val input = File(base, "in.srt").apply { writeText(srt) }

        assertThat(SubtitleSync(fakeCommand(exitCode = 1, output = "no speech found"), 1) { 100.0 }.sync(File(base, "v.mkv"), input, File(base, "o.srt")))
            .isEqualTo(SyncResult.Failed("ffsubsync failed: no speech found"))
        assertThat(SubtitleSync(fakeCommand(), 1) { null }.sync(File(base, "v.mkv"), input, File(base, "o.srt")))
            .isEqualTo(SyncResult.Failed("the length of the video can't be read"))
        val missing = SubtitleSync(File(base, "none").absolutePath, 1) { 100.0 }
        assertThat(missing.isAvailable).isFalse()
        assertThat(missing.sync(File(base, "v.mkv"), input, File(base, "o.srt"))).isInstanceOf(SyncResult.Failed::class.java)
    }
}

/** A stand-in for ffsubsync in [dir] which writes the subtitle unchanged and logs [log]. Its path. */
internal fun fakeFfsubsync(dir: File, log: String, exitCode: Int = 0): String {
    val logFile = File(dir, "ffsubsync-log.txt").apply { writeText(log) }
    val script = File(dir, "ffsubsync").apply {
        writeText(
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "ffsubsync 0.5.1"; exit 0; fi
            # video -i input -o output
            cp "${'$'}3" "${'$'}5"
            cat "${logFile.absolutePath}"
            exit $exitCode
            """.trimIndent() + "\n"
        )
        setExecutable(true)
    }
    return script.absolutePath
}

/** The log of ffsubsync with [speechFrames] and [score]. */
internal fun ffsubsyncLog(speechFrames: Double, score: Double, offset: Double = -2.43) =
    "total of speech segments: $speechFrames\nscore: $score\noffset seconds: $offset\nframerate scale factor: 1.000\n"

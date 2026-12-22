package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

internal class TranscriptionAudioTest {

    @TempDir
    lateinit var dir: File

    private fun script(name: String, script: String) = File(dir, name).apply {
        writeText("#!/bin/sh\n$script\n")
        setExecutable(true)
    }.absolutePath

    private fun fakeFfmpeg(script: String) = script("ffmpeg.sh", script)

    private val stereo by lazy { script("ffprobe.sh", "echo 2") }

    private fun audio(ffmpeg: String, maxRunning: Int = 1) = TranscriptionAudio(ffmpeg, stereo, maxRunning)

    @Test
    fun `should ask for the first audio track as 16 kHz mono FLAC`() {
        val video = File("/library/Movies/Kebi/Kebi.mkv")
        val audio = TranscriptionAudio("ffmpeg", "ffprobe", 1)

        assertThat(audio.arguments(video, 2))
            .containsSubsequence("-i", "/library/Movies/Kebi/Kebi.mkv", "-map", "0:a:0", "-ac", "1", "-ar", "16000", "-c:a", "flac", "pipe:1")
        // the dialogue of 5.1 and 7.1 is in the center
        assertThat(audio.arguments(video, 6)).containsSubsequence("-af", TranscriptionAudio.DIALOGUE_MIX, "-ar", "16000").doesNotContain("-ac")
        assertThat(audio.arguments(video, 8)).contains(TranscriptionAudio.DIALOGUE_MIX)
        assertThat(audio.arguments(video, null)).containsSubsequence("-ac", "1")
    }

    @Test
    fun `should read the channels of the first audio track`() {
        assertThat(TranscriptionAudio("ffmpeg", script("p6.sh", "echo 6"), 1).channels(File(dir, "v.mkv"))).isEqualTo(6)
        assertThat(TranscriptionAudio("ffmpeg", script("p0.sh", "exit 1"), 1).channels(File(dir, "v.mkv"))).isNull()
        assertThat(TranscriptionAudio("ffmpeg", File(dir, "none").absolutePath, 1).channels(File(dir, "v.mkv"))).isNull()
    }

    @Test
    fun `should stream what ffmpeg writes`() {
        val audio = audio(fakeFfmpeg("printf 'fLaC-sound'"))
        val out = ByteArrayOutputStream()

        assertThat(audio.stream(File(dir, "v.mkv")) { out }).isEqualTo(TranscriptionAudio.Result.Streamed)
        assertThat(out.toString()).isEqualTo("fLaC-sound")
    }

    @Test
    fun `should not open the response when ffmpeg can't read the video`() {
        val audio = audio(fakeFfmpeg("echo 'Stream map 0:a:0 matches no streams.' >&2; exit 1"))
        var opened = false

        val result = audio.stream(File(dir, "v.mkv")) { opened = true; ByteArrayOutputStream() }

        assertThat(result).isEqualTo(TranscriptionAudio.Result.Failed("Stream map 0:a:0 matches no streams."))
        assertThat(opened).isFalse()
    }

    @Test
    fun `should tell a video without an audio track from one which can't be read`() {
        assumeTrue(TranscriptionAudio().isAvailable, "ffmpeg is not installed")
        val silent = File(dir, "silent.mkv")
        val made = ProcessBuilder("ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "color=c=blue:s=64x64:d=1", silent.absolutePath).inheritIO().start().waitFor()
        assertThat(made).isZero()
        val broken = File(dir, "broken.mkv").apply { writeText("no video") }

        assertThat(TranscriptionAudio().stream(silent) { ByteArrayOutputStream() }).isEqualTo(TranscriptionAudio.Result.NoAudio)
        assertThat(TranscriptionAudio().stream(broken) { ByteArrayOutputStream() }).isInstanceOf(TranscriptionAudio.Result.Failed::class.java)
    }

    @Test
    fun `should only run so many at once`() {
        val marker = File(dir, "started")
        val audio = audio(fakeFfmpeg("touch '${marker.absolutePath}'; sleep 2; printf x"))
        val first = Thread.ofVirtual().start { audio.stream(File(dir, "v.mkv")) { ByteArrayOutputStream() } }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!marker.exists() && System.nanoTime() < until) Thread.sleep(20)

        assertThat(audio.stream(File(dir, "v.mkv")) { ByteArrayOutputStream() }).isEqualTo(TranscriptionAudio.Result.Busy)
        first.join()
        assertThat(audio.stream(File(dir, "v.mkv")) { ByteArrayOutputStream() }).isEqualTo(TranscriptionAudio.Result.Streamed)
    }

    @Test
    fun `should extract the sound of a real video`() {
        assumeTrue(TranscriptionAudio().isAvailable, "ffmpeg is not installed")
        val video = File(dir, "tone.mkv")
        val made = ProcessBuilder("ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-f", "lavfi",
            "-i", "color=c=blue:s=64x64:d=3", "-shortest", "-c:a", "aac", "-ac", "2", "-ar", "48000", video.absolutePath).inheritIO().start().waitFor()
        assertThat(made).isZero()
        val out = ByteArrayOutputStream()

        assertThat(TranscriptionAudio().stream(video) { out }).isEqualTo(TranscriptionAudio.Result.Streamed)

        val flac = out.toByteArray()
        assertThat(String(flac, 0, 4)).isEqualTo("fLaC")
        // STREAMINFO: 20 bits sample rate, 3 bits channels - 1
        val info = flac.copyOfRange(18, 21).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
        assertThat(info shr 4).isEqualTo(16000)
        assertThat((info shr 1) and 0x7).isEqualTo(0)
    }

    @Test
    fun `should mix a real 5_1 track from the dialogue`() {
        assumeTrue(TranscriptionAudio().isAvailable, "ffmpeg is not installed")
        fun surround(name: String, channel: String) = File(dir, name).also { video ->
            val made = ProcessBuilder("ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2:sample_rate=48000",
                "-filter_complex", "[0:a]pan=5.1|$channel=c0[a]", "-map", "[a]", "-c:a", "flac", video.absolutePath).inheritIO().start().waitFor()
            assertThat(made).isZero()
        }
        fun maxVolume(vararg input: String): Double {
            val output = ProcessBuilder("ffmpeg", *input, "-af", "volumedetect", "-f", "null", "-").redirectErrorStream(true).start()
                .inputStream.bufferedReader().readText()
            return Regex("max_volume: (-?[0-9.]+|-inf) dB").find(output)!!.groupValues[1].let { if (it == "-inf") Double.NEGATIVE_INFINITY else it.toDouble() }
        }
        fun mixed(video: File): Double {
            val flac = File(dir, video.name + ".flac")
            assertThat(TranscriptionAudio().stream(video) { flac.outputStream() }).isEqualTo(TranscriptionAudio.Result.Streamed)
            return maxVolume("-i", flac.absolutePath)
        }
        val dialogue = surround("center.mkv", "FC")
        val effects = surround("back.mkv", "BL")
        assertThat(TranscriptionAudio().channels(dialogue)).isEqualTo(6)

        // the center as loud as it is
        assertThat(mixed(dialogue)).isCloseTo(maxVolume("-i", dialogue.absolutePath), org.assertj.core.data.Offset.offset(1.0))
        // what is only in the surround is left out, a plain downmix has it
        assertThat(maxVolume("-i", effects.absolutePath, "-ac", "1")).isGreaterThan(-40.0)
        assertThat(mixed(effects)).isLessThan(-60.0)
    }

    @Test
    fun `should tell when ffmpeg is missing`() {
        assertThat(audio(File(dir, "none").absolutePath).isAvailable).isFalse()
    }
}

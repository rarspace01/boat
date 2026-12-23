package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer

internal class AudioLanguageTagTest {

    @TempDir
    lateinit var dir: File

    private fun box(type: String, vararg content: ByteArray): ByteArray {
        val body = content.fold(ByteArray(0)) { all, part -> all + part }
        return ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    }

    private fun mdhd(language: Int, version: Int = 0): ByteArray {
        val times = if (version == 1) 32 else 20
        return box("mdhd", ByteBuffer.allocate(times + 4).put(version.toByte()).putShort(times, language.toShort()).array())
    }

    private fun track(handler: String, header: ByteArray, vararg more: ByteArray) =
        box("trak", box("tkhd", ByteArray(84)), box("mdia", header, box("hdlr", ByteArray(8) + handler.toByteArray() + ByteArray(12)), *more))

    private fun mp4(vararg tracks: ByteArray) = File(dir, "v.mp4").apply {
        writeBytes(box("ftyp", ByteArray(8)) + box("mdat", ByteArray(1000)) + box("moov", box("mvhd", ByteArray(100)), *tracks))
    }

    private fun changedBytes(before: ByteArray, after: ByteArray): List<Int> {
        assertThat(after).hasSameSizeAs(before)
        return before.indices.filter { before[it] != after[it] }
    }

    @Test
    fun `should only change the language of the first audio track of a mp4`() {
        for (version in 0..1) {
            val file = mp4(track("vide", mdhd(UND)), track("soun", mdhd(UND, version)), track("soun", mdhd(UND)))
            val before = file.readBytes()

            assertThat(AudioLanguageTag().write(file, "ja")).isTrue()

            val expected = mp4Bytes(track("vide", mdhd(UND)), track("soun", mdhd(JPN, version)), track("soun", mdhd(UND)))
            assertThat(file.readBytes()).isEqualTo(expected)
            assertThat(changedBytes(before, expected)).hasSizeLessThanOrEqualTo(2)
            // tagged now
            assertThat(AudioLanguageTag().write(file, "de")).isFalse()
        }
    }

    private fun mp4Bytes(vararg tracks: ByteArray) =
        box("ftyp", ByteArray(8)) + box("mdat", ByteArray(1000)) + box("moov", box("mvhd", ByteArray(100)), *tracks)

    @Test
    fun `should leave a video alone which has a language, no audio or is no video`() {
        val files = listOf(
            mp4Bytes(track("soun", mdhd(JPN))),
            mp4Bytes(track("soun", mdhd(0))),
            mp4Bytes(track("soun", mdhd(UND), box("elng", ByteArray(8)))),
            mp4Bytes(track("vide", mdhd(UND))),
            "no video at all, only a text".toByteArray(),
            // cut off in the middle of the track
            mp4Bytes(track("soun", mdhd(UND))).dropLast(60).toByteArray(),
        )
        files.forEach { bytes ->
            val file = File(dir, "x.mp4").apply { writeBytes(bytes) }
            assertThat(AudioLanguageTag().write(file, "de")).isFalse()
            assertThat(file.readBytes()).isEqualTo(bytes)
        }
        assertThat(AudioLanguageTag().write(File(dir, "x.avi").apply { writeText("avi") }, "de")).isFalse()
    }

    @Test
    fun `should leave a mkv alone without mkvpropedit`() {
        val probe = File(dir, "ffprobe.sh").apply { writeText("#!/bin/sh\necho 1\n"); setExecutable(true) }
        val video = File(dir, "v.mkv").apply { writeText("mkv") }

        assertThat(AudioLanguageTag(File(dir, "none").path, probe.path).write(video, "de")).isFalse()
    }

    private fun installed(command: String) = runCatching { ProcessBuilder(command, "--version").start().waitFor() }.isSuccess

    private fun make(name: String, vararg options: String) = File(dir, name).also { video ->
        val made = ProcessBuilder("ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "color=c=blue:s=64x64:d=2", "-f", "lavfi", "-i", "sine=duration=2",
            "-f", "lavfi", "-i", "sine=duration=2", "-map", "0", "-map", "1", "-map", "2", "-c:a", "aac", *options, video.path).inheritIO().start().waitFor()
        assertThat(made).isZero()
    }

    private fun audioLanguages(video: File): List<String> {
        val output = ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "stream=codec_type:stream_tags=language", "-of", "csv=p=0", video.path)
            .start().inputStream.bufferedReader().readText()
        return output.trim().lines().map { it.substringAfter(',', "und").ifEmpty { "und" } }
    }

    /** The sound and pictures, to see that only the tag changed. */
    private fun content(video: File) =
        ProcessBuilder("ffmpeg", "-v", "error", "-i", video.path, "-map", "0", "-f", "md5", "-").start().inputStream.bufferedReader().readText()

    private fun shouldTag(extension: String) {
        val video = make("real.$extension")
        val before = content(video)
        assertThat(audioLanguages(video)).containsExactly("und", "und")

        assertThat(AudioLanguageTag().write(video, "de")).isTrue()

        assertThat(audioLanguages(video).first()).isIn("ger", "deu")
        assertThat(audioLanguages(video).last()).isEqualTo("und")
        assertThat(content(video)).isEqualTo(before).contains("MD5=")
        assertThat(AudioLanguageTag().write(video, "ja")).isFalse()
        assertThat(AudioLanguageTag().write(make("tagged.$extension", "-metadata:s:a:0", "language=fre"), "ja")).isFalse()
    }

    @Test
    fun `should tag a real mp4`() {
        assumeTrue(TranscriptionAudio().isAvailable, "ffmpeg is not installed")
        shouldTag("mp4")
    }

    @Test
    fun `should tag a real mkv`() {
        assumeTrue(TranscriptionAudio().isAvailable && installed("mkvpropedit"), "ffmpeg or mkvpropedit is not installed")
        shouldTag("mkv")
    }

    private companion object {
        const val UND = 0x55C4
        /** j, p, n as 5 bits each */
        const val JPN = (10 shl 10) or (16 shl 5) or 14
    }
}

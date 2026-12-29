package boat.reencode

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

internal class FfprobeStreamProbeTest {

    @Test
    fun `should read the video and every audio track of a mkv from mkvmerge`() {
        // mkvmerge writes the bitrates as tags, the cover picture is a video stream as well
        val json = """{"streams":[
            {"codec_name":"mjpeg","codec_type":"video","width":600,"height":800,"disposition":{"attached_pic":1},"tags":{}},
            {"codec_name":"h264","codec_type":"video","width":1920,"height":1080,"disposition":{"attached_pic":0},"tags":{"BPS":"9800000"}},
            {"codec_name":"dts","profile":"DTS-HD MA","codec_type":"audio","channels":6,"disposition":{"attached_pic":0},"tags":{"language":"eng"}},
            {"codec_name":"ac3","codec_type":"audio","channels":2,"disposition":{"attached_pic":0},"tags":{"language":"und","BPS-eng":"192000"}},
            {"codec_name":"subrip","codec_type":"subtitle","disposition":{"attached_pic":0,"forced":0},"tags":{"language":"eng"}},
            {"codec_name":"hdmv_pgs_subtitle","codec_type":"subtitle","disposition":{"attached_pic":0,"forced":1},"tags":{"language":"und"}}
        ],"format":{"duration":"2580.5"}}"""

        assertThat(FfprobeStreamProbe.parse(json)).isEqualTo(
            MediaStreams(
                videoCodec = "h264", width = 1920, height = 1080, videoBitrate = 9_800_000,
                audio = listOf(
                    AudioStream("dts", 6, null, "eng", "DTS-HD MA"),
                    AudioStream("ac3", 2, 192_000, null),
                ),
                durationSeconds = 2580.5,
                subtitles = listOf(SubtitleStream("subrip", "eng"), SubtitleStream("hdmv_pgs_subtitle", null, forced = true)),
            )
        )
    }

    @Test
    fun `should tell the duplicate cleanup what its own probe read`() {
        val withStreamBitrate = """{"streams":[{"codec_name":"h264","codec_type":"video","width":1280,"height":720,"bit_rate":"2500000",
            "disposition":{"attached_pic":0}}],"format":{"duration":"1400.0","bit_rate":"2800000","size":"490000000"}}"""
        val withContainerBitrate = """{"streams":[{"codec_name":"hevc","codec_type":"video","width":1920,"height":1080,
            "disposition":{"attached_pic":0},"tags":{"BPS":"1900000"}}],"format":{"duration":"1400.0","bit_rate":"2100000"}}"""
        val withSizeOnly = """{"streams":[{"codec_name":"hevc","codec_type":"video","width":1920,"height":1080,
            "disposition":{"attached_pic":0}}],"format":{"duration":"1000.0","size":"250000000"}}"""

        listOf(withStreamBitrate, withContainerBitrate, withSizeOnly).forEach { json ->
            // only this probe reads the sound, and with it the bitrate of the video alone
            assertThat(FfprobeStreamProbe.parse(json)!!.toVideoInfo().copy(videoBitrate = null, audioLanguages = null)).isEqualTo(boat.rename.FfprobeVideoProbe.parse(json))
        }
        assertThat(FfprobeStreamProbe.parse(withSizeOnly)!!.containerBitrate).isEqualTo(2_000_000)
        assertThat(FfprobeStreamProbe.parse(withContainerBitrate)!!.toVideoInfo().videoBitrate).isEqualTo(1_900_000)
    }

    @Test
    fun `should tell the bitrate of the video without the sound`() {
        val json = """{"streams":[{"codec_name":"hevc","codec_type":"video","width":1920,"height":1080},
            {"codec_name":"ac3","codec_type":"audio","channels":6,"bit_rate":"640000","tags":{"language":"ger"}},
            {"codec_name":"aac","codec_type":"audio","channels":2,"bit_rate":"160000"}],"format":{"duration":"1000.0","bit_rate":"2800000"}}"""

        val info = FfprobeStreamProbe.parse(json)!!.toVideoInfo()

        assertThat(info.bitrate).isEqualTo(2_800_000)
        assertThat(info.videoBitrate).isEqualTo(2_000_000)
        assertThat(info.audioLanguages).containsExactly("ger", null)
    }

    @Test
    fun `should not make up what ffprobe does not tell`() {
        assertThat(FfprobeStreamProbe.parse("""{"streams":[{"codec_type":"audio","codec_name":"aac"}],"format":{}}""")).isNull()
        assertThat(FfprobeStreamProbe.parse("not json")).isNull()
        val bare = FfprobeStreamProbe.parse("""{"streams":[{"codec_type":"video","codec_name":"hevc"}],"format":{"duration":"N/A"}}""")
        // read, there are none
        assertThat(bare).isEqualTo(MediaStreams("hevc", null, null, null, emptyList(), null, subtitles = emptyList()))
    }

    @Test
    fun `should only let ffprobe open local files`(@TempDir tempDir: Path) {
        val arguments = File(tempDir.toFile(), "arguments")
        val recording = File(tempDir.toFile(), "recording-ffprobe.sh").apply {
            writeText("#!/bin/sh\nfor a in \"$@\"; do echo \"\$a\"; done > '${arguments.path}'\n")
            setExecutable(true)
        }

        val result = FfprobeStreamProbe(recording.path).probe(File(tempDir.toFile(), "a.mkv"))

        assertThat(result).isInstanceOf(StreamProbeResult.Unreadable::class.java)
        assertThat(arguments.readLines()).containsSubsequence("-protocol_whitelist", "file", "-i")
    }

    @Test
    fun `should read a real video with two audio tracks`(@TempDir tempDir: Path) {
        assumeTrue(isInstalled("ffprobe") && isInstalled("ffmpeg"), "ffmpeg is not installed")
        val video = File(tempDir.toFile(), "test.mkv")
        val created = ProcessBuilder(
            "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=10:duration=3",
            "-f", "lavfi", "-i", "sine=duration=3", "-f", "lavfi", "-i", "sine=duration=3",
            "-map", "0", "-map", "1", "-map", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "ac3", "-ac:a:0", "6",
            "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=ger", video.path
        ).redirectErrorStream(true).start().waitFor()
        assumeTrue(created == 0 && video.exists(), "ffmpeg could not create the test video (no libx264?)")

        val streams = (FfprobeStreamProbe().probe(video) as? StreamProbeResult.Read)?.streams

        assertThat(streams?.videoCodec).isEqualTo("h264")
        assertThat(streams?.height).isEqualTo(360)
        assertThat(streams?.durationSeconds).isBetween(2.9, 3.2)
        assertThat(streams?.audio?.map { it.codec to it.channels }).containsExactly("ac3" to 6, "ac3" to 1)
        assertThat(streams?.audio?.map { it.language }).containsExactly("eng", "ger")
    }

    @Test
    fun `should read the subtitle tracks of a real video`(@TempDir tempDir: Path) {
        assumeTrue(isInstalled("ffprobe") && isInstalled("ffmpeg"), "ffmpeg is not installed")
        val subtitle = File(tempDir.toFile(), "test.srt").apply { writeText("1\n00:00:00,000 --> 00:00:02,000\nHello\n") }
        val video = File(tempDir.toFile(), "test.mkv")
        val created = ProcessBuilder(
            "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=10:duration=2",
            "-i", subtitle.path, "-i", subtitle.path, "-map", "0", "-map", "1", "-map", "2", "-c:v", "mpeg4", "-c:s", "srt",
            "-metadata:s:s:0", "language=eng", "-metadata:s:s:1", "language=ger", "-disposition:s:1", "forced", video.path
        ).redirectErrorStream(true).start().waitFor()
        assumeTrue(created == 0 && video.exists(), "ffmpeg could not create the test video")

        val streams = (FfprobeStreamProbe().probe(video) as? StreamProbeResult.Read)?.streams

        assertThat(streams?.subtitles).containsExactly(SubtitleStream("subrip", "eng"), SubtitleStream("subrip", "ger", forced = true))
    }

    private fun isInstalled(command: String): Boolean =
        runCatching { ProcessBuilder(command, "-version").redirectErrorStream(true).start().also { it.inputStream.readAllBytes() }.waitFor() == 0 }.getOrDefault(false)
}

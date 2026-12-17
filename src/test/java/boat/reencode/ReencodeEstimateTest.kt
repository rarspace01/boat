package boat.reencode

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test

internal class ReencodeEstimateTest {

    private val minutes45 = 45 * 60.0

    private fun bytes(bitrate: Long, seconds: Double) = (bitrate * seconds / 8).toLong()

    private fun streams(
        codec: String = "h264", height: Int = 1080, videoBitrate: Long? = 8_000_000,
        audio: List<AudioStream> = listOf(AudioStream("ac3", 6, 448_000, "eng")), seconds: Double = minutes45,
    ) = MediaStreams(codec, height * 16 / 9, height, videoBitrate, audio, seconds)

    @Test
    fun `should give a 1080p H264 episode the bitrate of a typical AV1 encode`() {
        val size = bytes(8_000_000 + 448_000, minutes45)

        val estimate = ReencodeEstimate.estimate(size, streams(), ReencodeOptions())!!

        // 3 Mbit/s video, 256 kbit/s Opus 5.1
        assertThat(estimate.estimatedBytes.toDouble()).isCloseTo(bytes(3_000_000 + 256_000, minutes45).toDouble(), within(size * 0.01))
        assertThat(estimate.isWorthIt).isTrue()
        assertThat(estimate.bytesAfter).isEqualTo(estimate.estimatedBytes)
    }

    @Test
    fun `should mix 7_1 down to the Opus bitrate of 5_1`() {
        assertThat(ReencodeEstimate.opusBitrate(2)).isEqualTo(128_000)
        assertThat(ReencodeEstimate.opusBitrate(6)).isEqualTo(256_000)
        assertThat(ReencodeEstimate.opusBitrate(8)).isEqualTo(256_000)
    }

    @Test
    fun `should need more for x265 and for a higher quality`() {
        val size = bytes(8_448_000, minutes45)
        fun estimate(options: ReencodeOptions) = ReencodeEstimate.estimate(size, streams(), options)!!.estimatedBytes

        val av1 = estimate(ReencodeOptions())
        assertThat(estimate(ReencodeOptions(codec = TargetCodec.HEVC))).isGreaterThan(av1)
        assertThat(estimate(ReencodeOptions(quality = TargetQuality.HIGH))).isGreaterThan(av1)
        assertThat(estimate(ReencodeOptions(quality = TargetQuality.SMALL))).isLessThan(av1)
        assertThat(estimate(ReencodeOptions(maxHeight = 720))).isLessThan(av1)
        // a lower maximum than the video has changes nothing
        assertThat(estimate(ReencodeOptions(maxHeight = 2160))).isEqualTo(av1)
    }

    @Test
    fun `should take longer to encode with x265, a higher quality, more pixels and fewer cores`() {
        val size = bytes(8_448_000, minutes45)
        fun seconds(options: ReencodeOptions, streams: MediaStreams = streams()) =
            ReencodeEstimate.estimate(size * 4, streams, options)!!.encodeSeconds

        // 45 min at 25 frames/s, SVT-AV1 at 30 frames/s at 1080p on 8 cores
        assertThat(seconds(ReencodeOptions())).isCloseTo(2250.0, within(1.0))
        assertThat(seconds(ReencodeOptions(codec = TargetCodec.HEVC))).isCloseTo(2250.0 * 1.5, within(1.0))
        assertThat(seconds(ReencodeOptions(quality = TargetQuality.HIGH))).isGreaterThan(2250.0)
        assertThat(seconds(ReencodeOptions(machine = EncodingMachine.CPU_4))).isCloseTo(4500.0, within(1.0))
        assertThat(seconds(ReencodeOptions(), streams(height = 2160))).isCloseTo(9000.0, within(10.0))
        // scaled down, only the smaller picture is encoded
        assertThat(seconds(ReencodeOptions(maxHeight = 1080), streams(height = 2160))).isCloseTo(2250.0, within(10.0))
    }

    @Test
    fun `should only count the encoding time of the files which are worth it`() {
        val small = streams(codec = "hevc", height = 720, videoBitrate = 900_000, audio = listOf(AudioStream("aac", 2, 128_000, null)))
        val files = listOf(
            AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", bytes(8_448_000, minutes45), streams()),
            AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E02.mkv", bytes(1_028_000, minutes45), small),
        )

        assertThat(ReencodeEstimate.groups(files, ReencodeOptions()).single().encodeSeconds).isCloseTo(2250.0, within(1.0))
    }

    @Test
    fun `should keep a file which is already small`() {
        // a lean x265 encode: re-encoding it to AV1 saves less than a quarter
        val streams = streams(codec = "hevc", height = 720, videoBitrate = 900_000, audio = listOf(AudioStream("aac", 2, 128_000, null)))
        val size = bytes(1_028_000, minutes45)

        val estimate = ReencodeEstimate.estimate(size, streams, ReencodeOptions())!!

        assertThat(estimate.isWorthIt).isFalse()
        assertThat(estimate.bytesAfter).isEqualTo(size)
        assertThat(ReencodeEstimate.estimate(size, streams, ReencodeOptions(minSavingPercent = 10))!!.isWorthIt).isTrue()
    }

    @Test
    fun `should take the video bitrate from the size if the file does not tell it`() {
        val audio = listOf(AudioStream("dts", 6, null, "eng", "DTS-HD MA"))
        val size = bytes(12_000_000 + 3_000_000, minutes45)

        val estimate = ReencodeEstimate.estimate(size, streams(videoBitrate = null, audio = audio), ReencodeOptions())!!

        assertThat(estimate.videoBitrate.toDouble()).isCloseTo(12_000_000.0, within(10_000.0))
    }

    @Test
    fun `should handle the audio as chosen`() {
        val audio = listOf(AudioStream("dts", 6, 1_509_000, "eng"), AudioStream("ac3", 2, 192_000, "ger"))
        val streams = streams(audio = audio)
        val size = bytes(8_000_000 + 1_701_000, minutes45)
        fun audioOf(target: AudioTarget) =
            ReencodeEstimate.estimate(size, streams, ReencodeOptions(audio = target))!!.estimatedBytes - bytes(3_000_000, minutes45)

        assertThat(audioOf(AudioTarget.KEEP).toDouble()).isCloseTo(bytes(1_701_000, minutes45).toDouble(), within(1_000_000.0))
        assertThat(audioOf(AudioTarget.OPUS).toDouble()).isCloseTo(bytes(256_000 + 128_000, minutes45).toDouble(), within(1_000_000.0))
        assertThat(audioOf(AudioTarget.OPUS_FIRST_TRACK).toDouble()).isCloseTo(bytes(256_000, minutes45).toDouble(), within(1_000_000.0))
    }

    @Test
    fun `should not estimate a file without length or resolution`() {
        assertThat(ReencodeEstimate.estimate(1000, streams(seconds = 0.0), ReencodeOptions())).isNull()
        assertThat(ReencodeEstimate.estimate(1000, MediaStreams("h264", null, null, null, emptyList(), 10.0), ReencodeOptions())).isNull()
    }

    @Test
    fun `should group the episodes by show and the movies by folder, the largest saving first`() {
        val episode = streams()
        val size = bytes(8_448_000, minutes45)
        val files = listOf(
            AnalysedFile("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", size, episode),
            AnalysedFile("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E02.mkv", size, episode),
            AnalysedFile("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E03.mkv", size, null, "timeout"),
            AnalysedFile("Series-Shows/A/Arapef/Arapef.S01E01.mkv", size, episode),
            AnalysedFile("Movies/A/Arapef (2009) {tmdb-5}.mkv", size, episode),
        )

        val groups = ReencodeEstimate.groups(files, ReencodeOptions())

        assertThat(groups.map { it.path }).containsExactly(
            "Series-Shows/D/Dobi {tvdb-1}", "Movies/A/Arapef (2009) {tmdb-5}", "Series-Shows/A/Arapef",
        )
        val dobi = groups.first()
        assertThat(dobi.files).isEqualTo(3)
        assertThat(dobi.worthIt).isEqualTo(2)
        assertThat(dobi.unread).isEqualTo(1)
        assertThat(dobi.sizeBytes).isEqualTo(3 * size)
        // the unread file is counted as it is
        assertThat(dobi.bytesAfter).isGreaterThan(size).isLessThan(2 * size)
        assertThat(dobi.name).isEqualTo("Dobi {tvdb-1}")
        assertThat(dobi.folder).isEqualTo("Series-Shows/D/Dobi {tvdb-1}")
        assertThat(dobi.video).isEqualTo("h264 1080p 8.0 Mbit/s")
        assertThat(dobi.audio).isEqualTo("ac3 5.1 eng")
        assertThat(groups[1].folder).isEqualTo("Movies/A")
    }
}

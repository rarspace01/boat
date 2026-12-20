package boat.reencode

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The codec the library would be re-encoded to, [efficiency] is the bitrate it needs for the quality of H.264,
 * [framesPerSecond1080p] how fast a typical encode of it runs on an 8-core desktop CPU at 1080p.
 */
enum class TargetCodec(val label: String, val efficiency: Double, val framesPerSecond1080p: Double) {
    AV1("AV1 (SVT-AV1 preset 6)", 0.5, 30.0),
    HEVC("H.265 (x265 medium)", 0.65, 20.0),
}

/**
 * How much quality is kept, [factor] scales the bitrate of [ReencodeEstimate.targetVideoBitrate]: AV1 at 1080p gets
 * 2, 3 and 4 Mbit/s. Less than 2 smooths the grain of film away and shows banding in dark scenes.
 */
enum class TargetQuality(val label: String, val factor: Double, val encodeTimeFactor: Double) {
    // a higher bitrate keeps more detail, which the encoder spends more time on
    SMALL("small, visible loss in dark and grainy scenes", 1.0, 0.9),
    BALANCED("balanced", 1.5, 1.0),
    HIGH("high, close to the source", 2.0, 1.15),
}

/** The machine which encodes, [speed] how fast it is against an 8-core desktop CPU: the encoders don't scale linearly. */
enum class EncodingMachine(val label: String, val speed: Double) {
    CPU_4("a 4-core CPU", 0.5),
    CPU_8("an 8-core CPU", 1.0),
    CPU_16("a 16-core CPU", 1.7),
    CPU_32("a 32-core CPU", 2.6),
}

enum class AudioTarget(val label: String) {
    KEEP("keep all tracks as they are"),
    OPUS("all tracks to Opus, 7.1 mixed down to 5.1"),
    OPUS_FIRST_TRACK("only the first track, as Opus, 7.1 mixed down to 5.1"),
}

/**
 * How the library would be re-encoded: [maxHeight] scales larger videos down (null keeps the resolution), a file is
 * only worth it if it gets at least [minSavingPercent] smaller, the others are kept as they are.
 */
data class ReencodeOptions(
    val codec: TargetCodec = TargetCodec.AV1,
    val quality: TargetQuality = TargetQuality.BALANCED,
    val maxHeight: Int? = null,
    val audio: AudioTarget = AudioTarget.OPUS,
    val minSavingPercent: Int = 25,
    val machine: EncodingMachine = EncodingMachine.CPU_8,
)

/** A video of the library, [relativePath] below the library root, [streams] null if ffprobe couldn't read it. */
data class AnalysedFile(val relativePath: String, val sizeBytes: Long, val streams: MediaStreams?, val problem: String? = null)

/**
 * What re-encoding a file would roughly give. [estimatedBytes] is the size it would have, [isWorthIt] if that is
 * [ReencodeOptions.minSavingPercent] smaller than now. [videoBitrate] is the bitrate of its video now, guessed from the
 * size of the file if the file doesn't tell it. [encodeSeconds] is how long re-encoding it would take.
 */
data class FileEstimate(
    val sizeBytes: Long,
    val estimatedBytes: Long,
    val isWorthIt: Boolean,
    val videoBitrate: Long,
    val encodeSeconds: Double = 0.0,
) {
    /** What the file takes after the re-encoding: the estimate if it is worth it, else it stays as it is. */
    val bytesAfter: Long get() = if (isWorthIt) estimatedBytes else sizeBytes

    /** How long the re-encoding takes: only the files which are worth it are re-encoded. */
    val encodeSecondsIfWorthIt: Double get() = if (isWorthIt) encodeSeconds else 0.0
}

/**
 * A rough guess what re-encoding the videos would save, from their header only (codec, resolution, bitrate): no frame
 * is decoded, so how hard a video is to compress (grain, animation, dark scenes) is not known. The video gets the
 * bitrate a typical encode of the [TargetCodec] needs for its resolution, unless the file is already smaller than that
 * would be (taking the efficiency of its codec into account), the audio a typical Opus bitrate for its channels. The
 * rest of the file (subtitles, the container) stays as it is.
 */
object ReencodeEstimate {

    /** What H.264 needs for a 1080p live action video of good quality, the base of [targetVideoBitrate]. */
    private const val H264_1080P_BITRATE = 4_000_000.0
    private const val PIXELS_1080P = 1920.0 * 1080
    // the bitrate doesn't grow with the pixels, a larger picture compresses better
    private const val PIXEL_EXPONENT = 0.75

    /** The bitrate a codec needs for the quality of H.264, codecs not listed count like H.264. */
    private val codecEfficiency = mapOf(
        "mpeg1video" to 2.2, "mpeg2video" to 1.8, "h263" to 1.8, "msmpeg4v2" to 1.4, "msmpeg4v3" to 1.4, "mpeg4" to 1.3,
        "wmv1" to 1.4, "wmv2" to 1.4, "wmv3" to 1.2, "vc1" to 1.1, "rv40" to 1.2, "vp8" to 1.05, "h264" to 1.0,
        "vp9" to 0.7, "hevc" to 0.65, "av1" to 0.5,
    )

    /** ffprobe doesn't give the frame rate to the analysis: most films have 24, most episodes 25 or 30 frames/s. */
    private const val ASSUMED_FRAME_RATE = 25.0

    /**
     * How long encoding [durationSeconds] of video in [width] x [height] with the [options] takes. The time grows with
     * the pixels of each frame; decoding the source and the audio are small against it.
     */
    fun encodeSeconds(durationSeconds: Double, width: Double, height: Int, options: ReencodeOptions): Double {
        val framesPerSecond = options.codec.framesPerSecond1080p * options.machine.speed * PIXELS_1080P / (width * height)
        return durationSeconds * ASSUMED_FRAME_RATE / framesPerSecond * options.quality.encodeTimeFactor
    }

    fun efficiency(codec: String?): Double = codecEfficiency[codec?.lowercase()] ?: 1.0

    /** The video bitrate a typical encode with the [options] has for a picture of [width] x [height]. */
    fun targetVideoBitrate(width: Int, height: Int, options: ReencodeOptions): Double =
        H264_1080P_BITRATE * options.codec.efficiency * options.quality.factor * (width.toDouble() * height / PIXELS_1080P).pow(PIXEL_EXPONENT)

    /** A typical Opus bitrate for the channels: 128 kbit/s for stereo, 256 for 5.1. More channels are mixed down to 5.1. */
    fun opusBitrate(channels: Int?): Long = when {
        channels == null || channels <= 2 -> 128_000
        else -> 256_000
    }

    /** The bitrate of the audio [track], the usual one of its codec if the file doesn't tell it. */
    fun audioBitrate(track: AudioStream): Long {
        track.bitrate?.let { return it }
        val channels = (track.channels ?: 2).coerceAtLeast(1)
        val profile = track.profile.orEmpty()
        return when (track.codec?.lowercase()) {
            "truehd", "mlp" -> 3_500_000
            "dts" -> when {
                "MA" in profile -> 3_000_000
                "HRA" in profile || "HR" in profile -> 1_500_000
                else -> 1_509_000
            }
            "flac", "alac" -> 450_000L * channels
            "eac3" -> if (channels > 2) 640_000 else 224_000
            "ac3" -> if (channels > 2) 448_000 else 192_000
            "aac" -> max(96_000L, 64_000L * channels)
            "opus" -> 48_000L * channels
            "vorbis" -> 64_000L * channels
            "mp3", "mp2" -> 192_000
            else -> if (track.codec?.startsWith("pcm_") == true) 768_000L * channels else 128_000L * channels
        }
    }

    /** The estimate for a file of [sizeBytes] with the [streams], null without its length or resolution. */
    fun estimate(sizeBytes: Long, streams: MediaStreams, options: ReencodeOptions): FileEstimate? {
        val duration = streams.durationSeconds?.takeIf { it > 0 } ?: return null
        val width = streams.width?.takeIf { it > 0 } ?: return null
        val height = streams.height?.takeIf { it > 0 } ?: return null
        val totalBitrate = sizeBytes * 8 / duration
        val audioNow = streams.audio.map(::audioBitrate)
        // a file which only tells its size: what isn't audio is video, the subtitles and the container are small
        val videoNow = streams.videoBitrate?.toDouble() ?: max(totalBitrate - audioNow.sum(), totalBitrate * 0.1)
        val rest = max(0.0, totalBitrate - videoNow - audioNow.sum())

        val outHeight = options.maxHeight?.let { min(it, height) } ?: height
        val outWidth = width.toDouble() * outHeight / height
        val pixelChange = (outWidth * outHeight / (width.toDouble() * height)).pow(PIXEL_EXPONENT)
        // a file already smaller than the target keeps its quality, it isn't made larger
        val videoAfter = min(
            targetVideoBitrate(outWidth.toInt(), outHeight, options),
            videoNow * options.codec.efficiency / efficiency(streams.videoCodec) * pixelChange,
        )
        val audioAfter = when (options.audio) {
            AudioTarget.KEEP -> audioNow.sum().toDouble()
            AudioTarget.OPUS -> streams.audio.zip(audioNow).sumOf { (track, now) -> min(now, opusBitrate(track.channels)).toDouble() }
            AudioTarget.OPUS_FIRST_TRACK -> streams.audio.zip(audioNow).firstOrNull()
                ?.let { (track, now) -> min(now, opusBitrate(track.channels)).toDouble() } ?: 0.0
        }
        val estimated = ((videoAfter + audioAfter + rest) * duration / 8).toLong()
        val worthIt = estimated <= sizeBytes * (100 - options.minSavingPercent) / 100
        return FileEstimate(sizeBytes, estimated, worthIt, videoNow.toLong(), encodeSeconds(duration, outWidth, outHeight, options))
    }

    /** The estimates of the files of a show (or a movie), what they are now and what they would be. */
    data class Group(
        /** The folder below the letter folder, e.g. "Series-Shows/D/Dobi {tvdb-1}". */
        val path: String,
        /** The folder of the files in the library, the letter folder for a movie which is directly in it. */
        val folder: String,
        val files: Int,
        val worthIt: Int,
        /** Files without an estimate: ffprobe couldn't read them, or they don't tell their length or resolution. */
        val unread: Int,
        val sizeBytes: Long,
        val bytesAfter: Long,
        /** How long re-encoding the files which are worth it would take. */
        val encodeSeconds: Double,
        val video: String,
        val audio: String,
    ) {
        val category: String get() = path.substringBefore('/')
        val name: String get() = path.substringAfterLast('/')
        val savedBytes: Long get() = sizeBytes - bytesAfter
    }

    /**
     * The files grouped by show (`Series-Shows/<letter>/<show>`) or movie (`Movies/<letter>/<movie>`, a movie directly
     * in the letter folder is a group of its own), the ones which save most first.
     */
    fun groups(files: Collection<AnalysedFile>, options: ReencodeOptions): List<Group> =
        files.groupBy { groupPath(it.relativePath) }.map { (path, groupFiles) -> group(path, groupFiles, options) }
            .sortedWith(compareByDescending<Group> { it.savedBytes }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.path })

    internal fun groupPath(relativePath: String): String {
        val parts = relativePath.split('/')
        return when {
            parts.size >= 4 -> parts.take(3).joinToString("/")
            parts.size == 3 -> parts.take(2).joinToString("/") + "/" + parts[2].substringBeforeLast('.')
            else -> relativePath
        }
    }

    /** The folder of the group of [relativePath] in the library, the letter folder for a movie which is directly in it. */
    internal fun groupFolder(relativePath: String): String =
        relativePath.split('/').let { parts -> parts.take(if (parts.size >= 4) 3 else parts.size - 1) }.joinToString("/")

    private fun group(path: String, files: List<AnalysedFile>, options: ReencodeOptions): Group {
        val estimates = files.map { file -> file to file.streams?.let { estimate(file.sizeBytes, it, options) } }
        val estimated = estimates.mapNotNull { (file, estimate) -> estimate?.let { file.streams!! to it } }
        val read = estimated.map { it.first }
        // the codec with the most bytes, the range of the heights and the mean video bitrate
        val codec = estimated.groupBy { it.first.videoCodec ?: "?" }.maxByOrNull { (_, list) -> list.sumOf { it.second.sizeBytes } }?.key
        val seconds = read.sumOf { it.durationSeconds ?: 0.0 }
        val meanBitrate = if (seconds > 0) estimated.sumOf { (streams, estimate) -> estimate.videoBitrate * (streams.durationSeconds ?: 0.0) } / seconds else 0.0
        val video = if (codec == null) "" else
            "$codec ${heightRange(read.mapNotNull { it.height })} " + String.format(java.util.Locale.ROOT, "%.1f Mbit/s", meanBitrate / 1_000_000)
        val audio = read.map(::audioSummary).groupingBy { it }.eachCount().maxByOrNull { it.value }
            ?.let { (summary, count) -> summary + if (count < read.size) " (most files)" else "" } ?: ""
        return Group(
            path = path,
            folder = groupFolder(files.first().relativePath),
            files = files.size,
            worthIt = estimated.count { it.second.isWorthIt },
            unread = files.size - estimated.size,
            sizeBytes = files.sumOf { it.sizeBytes },
            bytesAfter = estimates.sumOf { (file, estimate) -> estimate?.bytesAfter ?: file.sizeBytes },
            encodeSeconds = estimated.sumOf { it.second.encodeSecondsIfWorthIt },
            video = video,
            audio = audio,
        )
    }

    private fun heightRange(heights: List<Int>): String {
        val min = heights.minOrNull() ?: return ""
        val max = heights.max()
        return if (min == max) "${min}p" else "${min}p-${max}p"
    }

    /** "dts 5.1 eng + ac3 2.0 ger" */
    internal fun audioSummary(streams: MediaStreams): String =
        if (streams.audio.isEmpty()) "no audio"
        else streams.audio.joinToString(" + ") { track ->
            listOfNotNull(track.codec ?: "?", channelLayout(track.channels), track.language).joinToString(" ")
        }

    private fun channelLayout(channels: Int?): String? = when (channels) {
        null -> null
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${channels}ch"
    }
}

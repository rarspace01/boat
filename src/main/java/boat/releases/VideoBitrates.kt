package boat.releases

import kotlin.math.pow

/**
 * How much quality a video has to have, [factor] scales the bitrate of [VideoBitrates]: HEVC at 1080p needs 1.8, 2.6, 3.9
 * and 5.2 Mbit/s, H.264 2.8, 4, 6 and 8. [ANY] needs none: the most efficient codec
 * counts, then the size. [ANY] and [VERY_SMALL] are for what is there or offered already, nothing is re-encoded to them.
 */
enum class QualityLevel(val label: String, val factor: Double) {
    ANY("any, the best codec and of that the smallest, however bad it looks", 0.0),
    VERY_SMALL("very small, clear loss in dark and grainy scenes", 0.7),
    SMALL("small, visible loss in dark and grainy scenes", 1.0),
    BALANCED("balanced", 1.5),
    HIGH("high, close to the source", 2.0),
}

/** The bitrate a video needs for its picture and codec, for the re-encode estimate and for what is good enough. */
object VideoBitrates {
    /** What H.264 needs for a 1080p live action video at [QualityLevel.SMALL]. */
    private const val H264_1080P_BITRATE = 4_000_000.0
    private const val PIXELS_1080P = 1920.0 * 1080

    /** The sound of a usual release: its size only tells both. */
    const val SOUND_BITRATE = 500_000.0

    // the bitrate doesn't grow with the pixels, a larger picture compresses better
    const val PIXEL_EXPONENT = 0.75

    /** The bitrate a codec needs for the quality of H.264, by the `codec_name` of ffprobe. */
    private val codecEfficiency = mapOf(
        "mpeg1video" to 2.2, "mpeg2video" to 1.8, "h263" to 1.8, "msmpeg4v2" to 1.4, "msmpeg4v3" to 1.4, "mpeg4" to 1.3,
        "wmv1" to 1.4, "wmv2" to 1.4, "wmv3" to 1.2, "vc1" to 1.1, "rv40" to 1.2, "vp8" to 1.05, "h264" to 1.0,
        "vp9" to 0.7, "hevc" to 0.65, "av1" to 0.5,
    )

    /** Codecs not listed count like H.264. */
    fun efficiency(codec: String?): Double = codecEfficiency[codec?.lowercase()] ?: 1.0

    /** What a video of [width] x [height] needs in a codec of this [efficiency] for the [factor] of a [QualityLevel]. */
    fun needed(width: Int, height: Int, efficiency: Double, factor: Double): Double =
        H264_1080P_BITRATE * efficiency * factor * (width.toDouble() * height / PIXELS_1080P).pow(PIXEL_EXPONENT)
}

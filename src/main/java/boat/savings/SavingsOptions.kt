package boat.savings

import boat.releases.ReleaseResolution
import boat.rename.QualityLevel
import boat.rename.SpaceSaving
import boat.rename.VideoInfo
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.VideoCodec

/** What a run of the search for smaller versions looks at and what it suggests. */
data class SavingsOptions(
    val movies: Boolean = true,
    val series: Boolean = true,
    /** Only videos of at least this resolution are looked at. */
    val fromHeight: Int = ReleaseResolution.FULL_HD,
    /** The least resolution of a smaller version. */
    val minimumHeight: Int = SpaceSaving.DEFAULT_MINIMUM_HEIGHT,
    val level: QualityLevel = QualityLevel.BALANCED,
    val minimumSavingPercent: Int = 30,
    /** The run ends after this many searches, the next one goes on behind it. */
    val searches: Int = 100,
) {
    private val rule = SpaceSaving(minimumHeight, level)

    /** What a title was checked for: with other values it is checked again. */
    val key: String get() = "$fromHeight-$minimumHeight-$level-$minimumSavingPercent"

    /** Whether [newBytes] instead of [oldBytes] save enough. */
    fun isWorthIt(oldBytes: Long, newBytes: Long): Boolean = newBytes <= oldBytes * (100 - minimumSavingPercent) / 100

    /** The size the smallest version which could be suggested has: HEVC in the least resolution, AV1 is rare. */
    fun smallestBytes(seconds: Double): Long = (neededBitrate(minimumHeight, "hevc") * seconds / 8).toLong()

    /** The bitrate a release of this height and codec needs with its sound, as only its whole size is known. */
    private fun neededBitrate(height: Int, codec: String): Double = rule.neededBitrate(height * 16 / 9, height, codec) + SOUND_BITRATE

    /** Whether the name of a release tells the resolution, and nothing which speaks against it (a disc, a screener, an upscale, a fake). */
    fun isAcceptable(hit: SearchHit, searchString: String): Boolean {
        val name = hit.releaseName
        return (ReleaseResolution.heightOf(name) ?: 0) >= minimumHeight && !TorrentRating.isAiUpscale(name, searchString) &&
            !TorrentRating.isFullDisc(name) && !TorrentRating.isEarlyRelease(name, searchString) && !TorrentRating.isTooSmall(name, hit.sizeInMB)
    }

    /**
     * Whether [bytes] for [seconds] of video are enough for the quality, by the resolution and codec the [name] of the
     * release tells. A name without a codec counts as H.264, which needs the most.
     */
    fun hasEnoughBitrate(name: String, bytes: Long, seconds: Double): Boolean =
        seconds > 0 && bytes * 8 / seconds >= neededBitrate(ReleaseResolution.heightOf(name) ?: return false, codecOf(name))

    companion object {
        /** The sound of a usual release: its size only tells both. The duplicate cleanup looks at the video alone. */
        const val SOUND_BITRATE = 500_000.0

        /** The codec the [name] of a release tells, as ffprobe calls it. */
        fun codecOf(name: String): String = when (VideoCodec.of(name) ?: VideoCodec.DEFAULT) {
            VideoCodec.AV1 -> "av1"
            VideoCodec.HEVC -> "hevc"
            VideoCodec.VP9 -> "vp9"
            VideoCodec.VC1 -> "vc1"
            VideoCodec.MPEG4_PART2 -> "mpeg4"
            VideoCodec.MPEG2 -> "mpeg2video"
            VideoCodec.MPEG1 -> "mpeg1video"
            // ffprobe hardly reads VVC yet: counts like H.264, so nothing is suggested the cleanup wouldn't keep
            VideoCodec.H264, VideoCodec.VVC -> "h264"
        }

        fun videoBitrateOf(info: VideoInfo): Long? = info.videoBitrate ?: info.bitrate
    }
}

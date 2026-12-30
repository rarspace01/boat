package boat.rename

import boat.releases.QualityLevel
import boat.releases.VideoBitrates

/**
 * The rule for a library which should take less space: the smallest version which is good enough is the best one, not the
 * one with the highest quality. Good enough is a picture of at least [minimumHeight] with the bitrate of the [level] for its
 * size and codec. The duplicate cleanup keeps by it ([DuplicateCleaner]) and the search for smaller versions suggests by
 * it, so what one suggests the other keeps. At [QualityLevel.ANY] every bitrate is enough, and of those of about the
 * same size ([SIMILAR_SIZE]) the most efficient codec is the best.
 */
data class SpaceSaving(
    val minimumHeight: Int = DEFAULT_MINIMUM_HEIGHT,
    val level: QualityLevel = QualityLevel.BALANCED,
    /** Whether the movies are decided by it as well, or only the episodes. */
    val includesMovies: Boolean = false,
) {
    /** Whether the bitrate doesn't matter, only the codec and the size. */
    val isAnyQuality: Boolean get() = level == QualityLevel.ANY

    /** Whether the duplicates of this [key] ([DuplicateCleaner.DuplicateGroup.key]) are decided by it. */
    fun appliesTo(key: String): Boolean = includesMovies || DuplicateCleaner.isEpisodeKey(key)

    /** Whether a video as ffprobe read it is good enough. One which doesn't tell its picture, codec or bitrate isn't. */
    fun isGoodEnough(info: VideoInfo): Boolean {
        if (isAnyQuality) return DuplicateCleaner.resolutionClassOf(info) >= minimumHeight
        val bitrates = Bitrates.of(info, level) ?: return false
        return DuplicateCleaner.resolutionClassOf(info) >= minimumHeight && bitrates.isEnough
    }

    /** The bitrate a video needs to be good enough, without its sound. */
    fun neededBitrate(width: Int, height: Int, codec: String?): Double =
        VideoBitrates.needed(width, height, VideoBitrates.efficiency(codec), level.factor)

    /** The bitrate a video has and the one it [needed] for a quality, both without the sound. */
    data class Bitrates(val actual: Long, val needed: Double) {
        val isEnough: Boolean get() = actual >= needed

        companion object {
            /** Null if the video doesn't tell its picture, codec or bitrate. */
            fun of(info: VideoInfo, level: QualityLevel): Bitrates? {
                val width = info.width?.takeIf { it > 0 } ?: return null
                val height = info.height?.takeIf { it > 0 } ?: return null
                val codec = info.codec ?: return null
                val actual = info.videoBitrate ?: info.bitrate ?: return null
                return Bitrates(actual, VideoBitrates.needed(width, height, VideoBitrates.efficiency(codec), level.factor))
            }
        }
    }

    companion object {
        const val DEFAULT_MINIMUM_HEIGHT = 1080

        /** Good enough versions which are at most this much larger than the smallest one compete by their quality. */
        const val SIMILAR_SIZE = 0.10
    }
}

package boat.releases

/** The resolution the name of a release tells, without the file itself. */
object ReleaseResolution {
    /** The height of a Full HD picture, a video below it is of low quality. */
    const val FULL_HD = 1080

    // "1080p", "1080i", "hd720p30"
    private val heightPattern = "(?i)(?<![a-z0-9])(?:hd)?([0-9]{3,4})[pi](?:[0-9]{2})?(?![a-z0-9])".toRegex()

    // "1920x1080"
    private val dimensionsPattern = "(?i)(?<![a-z0-9])[0-9]{3,4}x([0-9]{3,4})(?![a-z0-9])".toRegex()
    private val uhdPattern = "(?i)(?<![a-z0-9])(?:4k|uhd)(?![a-z0-9])".toRegex()

    /**
     * The height the release [name] tells (1080 for "1080p"), null if it tells none. An explicit height counts before
     * "4K" and "UHD": "Title 4K Remastered 1080p" and "Title UHD BluRay 1080p" are 1080p. Of several the lowest counts,
     * a release which names two doesn't tell which one it is.
     */
    fun heightOf(name: String): Int? =
        heightPattern.findAll(name).map { it.groupValues[1].toInt() }.minOrNull()
            ?: dimensionsPattern.find(name)?.let { it.groupValues[1].toInt() }
            ?: 2160.takeIf { uhdPattern.containsMatchIn(name) }
}

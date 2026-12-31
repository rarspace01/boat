package boat.rename

import java.util.Locale

/** What was really deleted, not what should have been: [files] with [bytes] in total. */
data class FreedSpace(val files: Int, val bytes: Long) {

    operator fun plus(other: FreedSpace) = FreedSpace(files + other.files, bytes + other.bytes)

    /** E.g. "3 file(s), 4.20 GB", in a unit which also tells something about subtitles. */
    override fun toString(): String {
        val (divisor, unit) = UNITS.firstOrNull { bytes >= it.first } ?: UNITS.last()
        return "%d file(s), %.2f %s".format(Locale.ROOT, files, bytes / divisor.toDouble(), unit)
    }

    companion object {
        val NONE = FreedSpace(0, 0)
        private val UNITS = listOf(1L shl 40 to "TB", 1L shl 30 to "GB", 1L shl 20 to "MB", 1L shl 10 to "KB")
    }
}

package boat.rename

import boat.core.LoggerDelegate
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The srt files among the [SubtitleDuplicates] which say the same at the same times as another one, so it doesn't
 * matter which of them stays. The paths are relative to the library.
 */
object IdenticalSubtitles {

    /** [subtitle] can go, [sameAs] stays. */
    data class Copy(val subtitle: String, val sameAs: String)

    private val logger by LoggerDelegate()

    /** A file which is larger is no srt, whatever its name says. */
    private const val MAX_BYTES = 10L * 1024 * 1024
    private const val UTF8_BOM = "\u00EF\u00BB\u00BF"

    /** The copies in [result], those of another release first: what they are the same as may be a copy itself. */
    fun find(libraryFolder: File, result: SubtitleDuplicates.Result): List<Copy> {
        val leftovers = result.leftovers.mapNotNull { leftover ->
            (listOfNotNull(leftover.sameAs) + leftover.others).map { Copy(leftover.subtitle, it) }.firstOrNull { isCopy(libraryFolder, it) }
        }
        val duplicates = result.duplicates.flatMap { duplicate ->
            val folder = duplicate.video.substringBeforeLast('/', "")
            // the one next to the video with the shortest name stays, "Movie.en.srt" and not "Subs/Movie.eng.srt"
            val kept = mutableListOf<String>()
            duplicate.subtitles
                .sortedWith(compareBy({ it.substringBeforeLast('/', "") != folder }, { it.length }, { it }))
                .mapNotNull { path ->
                    val copy = kept.map { Copy(path, it) }.firstOrNull { isCopy(libraryFolder, it) }
                    if (copy == null) kept += path
                    copy
                }
        }
        return leftovers + duplicates
    }

    /** Deletes the [copies] which still are the same as the one which stays, returns those which were deleted. */
    fun delete(libraryFolder: File, copies: List<Copy>): List<Copy> = copies.filter { copy ->
        val isDeleted = isCopy(libraryFolder, copy) && File(libraryFolder, copy.subtitle).delete()
        if (isDeleted) logger.info("DELETE '{}', the same as '{}'", copy.subtitle, copy.sameAs)
        else logger.warn("kept '{}', it changed since the analysis or can't be deleted", copy.subtitle)
        isDeleted
    }

    private fun isCopy(libraryFolder: File, copy: Copy): Boolean {
        val subtitle = File(libraryFolder, copy.subtitle)
        val sameAs = File(libraryFolder, copy.sameAs)
        return try {
            // two names of one file (a link) are no copy, deleting one could leave a dead link
            val text = textOf(subtitle) ?: return false
            text == textOf(sameAs) && !Files.isSameFile(subtitle.toPath(), sameAs.toPath())
        } catch (e: IOException) {
            logger.warn("can't compare '{}' with '{}': {}", copy.subtitle, copy.sameAs, e.message)
            false
        }
    }

    /** The text of an srt without what no player shows: the byte order mark, the kind of line ends and blanks at them. */
    private fun textOf(file: File): String? {
        if (!file.extension.equals("srt", ignoreCase = true) || !file.isFile || file.length() > MAX_BYTES) return null
        // one character per byte, so files in any encoding are compared without a loss
        return file.readText(Charsets.ISO_8859_1).removePrefix(UTF8_BOM).lines().joinToString("\n") { it.trimEnd(' ', '\t') }
            .trim('\n').takeIf { it.isNotEmpty() }
    }
}

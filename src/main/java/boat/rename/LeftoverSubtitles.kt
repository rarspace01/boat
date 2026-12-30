package boat.rename

import boat.core.LoggerDelegate
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** What is done with the [SubtitleDuplicates.Leftover]s, all of a kind at once. The paths are relative to the library. */
object LeftoverSubtitles {

    enum class Action {
        /** Deletes those whose video has a subtitle of the same language and kind under its own name. */
        DELETE_REPLACED,

        /** Deletes those whose video has no such subtitle. */
        DELETE_OTHERS,

        /** Gives those whose video has no such subtitle the name of the video, so the players show them. */
        RENAME_OTHERS,
    }

    private val logger by LoggerDelegate()

    /** The [leftovers] which the [action] is for. */
    fun affected(action: Action, leftovers: List<SubtitleDuplicates.Leftover>): List<SubtitleDuplicates.Leftover> = when (action) {
        Action.DELETE_REPLACED -> leftovers.filter { it.sameAs != null }
        Action.DELETE_OTHERS -> leftovers.filter { it.sameAs == null }
        Action.RENAME_OTHERS -> leftovers.filter { it.sameAs == null && it.renameTo != null }
    }

    /** Does the [action], returns the paths of which the folders changed. A file which can't be changed is left as it is. */
    fun apply(action: Action, libraryFolder: File, leftovers: List<SubtitleDuplicates.Leftover>): List<String> =
        affected(action, leftovers).flatMap { leftover ->
            val file = File(libraryFolder, leftover.subtitle)
            try {
                if (action == Action.RENAME_OTHERS) {
                    val target = leftover.renameTo!!
                    // fails if the name is taken, e.g. by the same language of a third release
                    Files.move(file.toPath(), File(libraryFolder, target).toPath())
                    logger.info("MOVE '{}' -> '{}'", leftover.subtitle, target)
                    listOf(leftover.subtitle, target)
                } else {
                    Files.delete(file.toPath())
                    logger.info("DELETE '{}'", leftover.subtitle)
                    listOf(leftover.subtitle)
                }
            } catch (e: IOException) {
                logger.warn("kept '{}': {}", leftover.subtitle, e.toString())
                emptyList()
            }
        }
}

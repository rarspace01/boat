package boat.core

import java.io.File
import java.io.Writer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Writing a file which must never be left half written, e.g. a cache. */
object AtomicFile {

    /**
     * Writes [target] with [write]: next to it first and then moved over it in one step, so a kill while writing (the
     * restart of a deploy) leaves the old file, not a broken one which would drop the whole cache on the next start.
     */
    fun write(target: File, write: (Writer) -> Unit) {
        val file = target.absoluteFile
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.bufferedWriter().use(write)
        try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

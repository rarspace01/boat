package boat.subtitles

import boat.core.LoggerDelegate
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * The only way boat changes a video: a new file is written next to it ([PART]) and takes its place in one step once it was
 * checked. A kill or a power cut leaves the old video or the new one, never a broken one.
 */
internal object VideoReplacement {
    private val logger by LoggerDelegate()

    /** No extension of a video, a player or boat doesn't take the unfinished file for one. */
    const val PART = ".boat-part"
    private const val SPARE_BYTES = 512L * 1024 * 1024
    /** The containers differ a bit in size, the tracks don't. */
    private const val SMALLEST = 0.9

    /**
     * [write] writes and checks the new file, null if it is fine. [beforeSwap] is called with it right before it takes the
     * place of [video] as [target], false stops it.
     */
    fun replace(video: File, target: File, beforeSwap: (File) -> Boolean, write: (File) -> SubtitleEmbedder.Result?): SubtitleEmbedder.Result {
        fun failed(reason: String) = SubtitleEmbedder.Result.Failed(reason)
        if (target != video && target.exists()) return failed("${target.name} is there already")
        val size = video.length()
        val modified = video.lastModified()
        if (video.parentFile.usableSpace < size + SPARE_BYTES) return failed("not enough space for a copy of the video")
        val part = File(video.parentFile, video.name + PART)
        try {
            part.delete()
            write(part)?.let { return it }
            if (part.length() < size * SMALLEST) return failed("the new file is too small")
            // on the disk before the old one goes
            FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
            runCatching { Files.setPosixFilePermissions(part.toPath(), Files.getPosixFilePermissions(video.toPath())) }
            if (!video.isFile || video.length() != size || video.lastModified() != modified) return failed("the video changed meanwhile")
            if (!beforeSwap(part)) return SubtitleEmbedder.Result.Interrupted
            if (target == video) Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else {
                // fails if a file of that name came meanwhile
                Files.move(part.toPath(), target.toPath())
                if (!video.delete()) logger.warn("{} can't be deleted, it is {} now", video, target.name)
            }
            return SubtitleEmbedder.Result.Embedded(target)
        } catch (e: Exception) {
            return failed(e.message ?: e.javaClass.simpleName)
        } finally {
            part.delete()
        }
    }
}

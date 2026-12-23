package boat.subtitles

import java.io.File
import java.nio.file.Files

/**
 * Writes the spoken language into a video which gets no subtitle it could be written with ([SubtitleEmbedder]): into a copy
 * of the video, which takes its place ([VideoReplacement]). Only if its audio has no language yet, a copy only for the note isn't worth it.
 */
class VideoLabeler(
    private val tag: AudioLanguageTag = AudioLanguageTag(), private val notes: VideoNotes = VideoNotes(), private val embedder: SubtitleEmbedder = SubtitleEmbedder(),
) {
    /** Null if there is nothing to write. */
    fun label(video: File, language: String, note: VideoNote, beforeSwap: (File) -> Boolean): SubtitleEmbedder.Result? {
        val extension = video.extension.lowercase()
        if (!tag.isMissing(video, extension)) return null
        val before = embedder.streams(video) ?: return SubtitleEmbedder.Result.Failed("ffprobe can't read the video")
        return VideoReplacement.replace(video, video, beforeSwap) { part ->
            Files.copy(video.toPath(), part.toPath())
            val after = when {
                extension == "mkv" && !notes.put(part, note) -> return@replace SubtitleEmbedder.Result.Failed("the original hash can't be written into the new file")
                !tag.write(part, language, extension) -> return@replace SubtitleEmbedder.Result.Failed("the language can't be written")
                else -> embedder.streams(part)
            }
            // the comment of a mkv may be the note
            val expected = before.speaking(language).copy(comment = after?.comment)
            // the size of the file changed, some containers tell the length by it
            if (after?.copy(seconds = before.seconds) != expected) SubtitleEmbedder.Result.Failed("the new file isn't the same") else null
        }
    }
}

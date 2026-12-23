package boat.subtitles

import boat.core.LoggerDelegate
import boat.reencode.MissingSubtitles
import boat.rename.Ffprobe
import com.google.gson.JsonObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Puts a srt file into its video as a subtitle track, nothing is encoded again: a mkv with `mkvmerge`, a mp4 with
 * `ffmpeg`, an avi (which can't have one players read) becomes a mkv. The container has to be written as a whole, so it
 * is written next to the video ([PART]) and only takes its place once it was read back and has every track, chapter
 * and the length of the video and the new subtitle ([difference]).
 */
class SubtitleEmbedder(
    private val mkvmerge: String = "mkvmerge", private val ffmpeg: String = "ffmpeg", private val ffprobe: String = "ffprobe",
    private val putNote: (File, VideoNote) -> Boolean = VideoNotes()::put,
) {

    sealed interface Result {
        /** [video] has the subtitle now, for an avi the mkv which took its place. */
        data class Embedded(val video: File) : Result

        /** The video and the subtitle are as they were. */
        data class Failed(val reason: String) : Result

        /** Nothing changed as boat is ending, it is to be tried again after the restart. */
        data object Interrupted : Result
    }

    /** [beforeSwap] is called with the checked new file right before it takes the place of [video], false stops it. */
    fun embed(
        video: File, subtitle: File, language: String, hearingImpaired: Boolean, note: VideoNote?, beforeSwap: (File) -> Boolean = { true },
    ): Result {
        val extension = video.extension.lowercase()
        if (extension !in EXTENSIONS) return Result.Failed("a $extension can't take a subtitle")
        val target = target(video)
        if (target != video && target.exists()) return Result.Failed("${target.name} is there already")
        val size = video.length()
        val modified = video.lastModified()
        if (video.parentFile.usableSpace < size + SPARE_BYTES) return Result.Failed("not enough space for a copy of the video")
        val before = streams(video) ?: return Result.Failed("ffprobe can't read the video")
        val part = File(video.parentFile, video.name + PART)
        try {
            part.delete()
            val isMp4 = extension in MP4
            val command = if (isMp4) mp4(video, subtitle, part, language, hearingImpaired, note, before) else mkv(video, subtitle, part, language, hearingImpaired)
            val answer = MediaTool.run(command) ?: return Result.Failed("${command.first()} is not installed")
            if (answer.exit in ENDED_BY_SIGNAL) return Result.Interrupted
            // mkvmerge: 1 is done with warnings
            if (answer.exit > (if (isMp4) 0 else 1)) return Result.Failed("${command.first()}: ${answer.output.takeLast(MAX_ERROR_LENGTH)}")
            // before it takes the place of the video: the hash of that can't be read any more then, whatever happens
            if (!isMp4 && note != null && !putNote(part, note)) return Result.Failed("the original hash can't be written into the new file")
            val after = streams(part) ?: return Result.Failed("the new file can't be read")
            difference(before, after, language)?.let { return Result.Failed("the new file isn't the same: $it") }
            if (part.length() < size * SMALLEST) return Result.Failed("the new file is too small")
            // on the disk before the old one goes
            FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
            runCatching { Files.setPosixFilePermissions(part.toPath(), Files.getPosixFilePermissions(video.toPath())) }
            if (!video.isFile || video.length() != size || video.lastModified() != modified) return Result.Failed("the video changed meanwhile")
            if (!beforeSwap(part)) return Result.Interrupted
            if (target == video) Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else {
                // fails if a file of that name came meanwhile
                Files.move(part.toPath(), target.toPath())
                if (!video.delete()) logger.warn("{} can't be deleted, it is {} now", video, target.name)
            }
            return Result.Embedded(target)
        } catch (e: Exception) {
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            part.delete()
        }
    }

    private fun mkv(video: File, subtitle: File, part: File, language: String, hearingImpaired: Boolean): List<String> = listOf(
        mkvmerge, "-o", part.absolutePath, video.absolutePath,
        "--language", "0:$language", "--default-track-flag", "0:no", "--hearing-impaired-flag", if (hearingImpaired) "0:yes" else "0:no",
        "--sub-charset", "0:UTF-8", subtitle.absolutePath,
    )

    private fun mp4(video: File, subtitle: File, part: File, language: String, hearingImpaired: Boolean, note: VideoNote?, before: Streams): List<String> {
        val number = before.tracks.count { it.type == "subtitle" }
        val code = SubtitleProviders.threeLetter(language) ?: language
        return listOf(
            // the data tracks are the chapters, which ffmpeg writes again
            ffmpeg, "-nostdin", "-v", "error", "-y", "-i", video.absolutePath, "-i", subtitle.absolutePath, "-map", "0", "-map", "-0:d", "-map", "1:0",
            "-map_metadata", "0", "-c", "copy", "-c:s:$number", "mov_text", "-metadata:s:s:$number", "language=$code",
            "-disposition:s:$number", if (hearingImpaired) "hearing_impaired" else "0",
        ) + (note?.let { listOf("-metadata", "comment=${VideoNote.comment(before.comment, it)}") } ?: emptyList()) +
                // unofficial: Dolby Vision is only kept with it
                listOf("-strict", "unofficial", "-movflags", "+faststart", "-f", "mp4", part.absolutePath)
    }

    internal data class Track(val type: String, val codec: String?, val width: Int?, val height: Int?, val channels: Int?, val language: String?, val dolbyVision: Boolean)
    internal data class Streams(val tracks: List<Track>, val chapters: Int, val seconds: Double?, val comment: String?)

    internal fun streams(video: File): Streams? {
        val root = (Ffprobe.run(ffprobe, PROBE_SECONDS, video, listOf("-show_streams", "-show_chapters", "-show_format")) as? Ffprobe.Answer.Json)?.root ?: return null
        fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString
        fun JsonObject.tag(name: String) = get("tags")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.asString
        val tracks = root.getAsJsonArray("streams")?.map { it.asJsonObject }?.filter { it.text("codec_type") != "data" }?.map { stream ->
            Track(
                stream.text("codec_type").orEmpty(), stream.text("codec_name"), stream.text("width")?.toIntOrNull(), stream.text("height")?.toIntOrNull(),
                stream.text("channels")?.toIntOrNull(), stream.tag("language")?.takeIf { it != "und" }?.let { MissingSubtitles.language(it) ?: it },
                stream.get("side_data_list")?.toString().orEmpty().contains("DOVI"),
            )
        } ?: return null
        val format = root.getAsJsonObject("format")
        return Streams(tracks, root.getAsJsonArray("chapters")?.size() ?: 0, format?.text("duration")?.toDoubleOrNull(), format?.tag("comment"))
    }

    companion object {
        private val logger by LoggerDelegate()

        /** Where [video] is now: the mkv made of it if it was an avi, else itself. */
        fun current(video: File): File = if (video.isFile) video else target(video).takeIf { it.isFile } ?: video

        /** Where [video] is once it has a subtitle: an avi becomes a mkv. */
        fun target(video: File): File =
            if (video.extension.equals("avi", ignoreCase = true)) File(video.parentFile, "${video.nameWithoutExtension}.mkv") else video

        private val MP4 = setOf("mp4", "m4v")
        val EXTENSIONS = MP4 + "mkv" + "avi"
        /** No extension of a video, a player or boat doesn't take the unfinished file for one. */
        const val PART = ".boat-part"
        private const val SPARE_BYTES = 512L * 1024 * 1024
        /** SIGINT and SIGTERM: the service manager ends boat and the programs it runs. */
        private val ENDED_BY_SIGNAL = setOf(130, 143)
        /** The containers differ a bit in size, the tracks don't. */
        private const val SMALLEST = 0.9
        private const val PROBE_SECONDS = 120L
        private const val MAX_ERROR_LENGTH = 300

        /** What [after] lacks of [before] besides one more subtitle in [language], null if nothing. */
        internal fun difference(before: Streams, after: Streams, language: String): String? {
            val rest = after.tracks.toMutableList()
            val added = rest.indexOfLast { it.type == "subtitle" && it.language == language }
            if (added < 0) return "it has no subtitle in $language"
            rest.removeAt(added)
            return when {
                rest != before.tracks -> "the tracks $rest instead of ${before.tracks}"
                after.chapters != before.chapters -> "${after.chapters} chapters instead of ${before.chapters}"
                // a subtitle may make it longer
                before.seconds != null && (after.seconds == null || after.seconds < before.seconds - 2) -> "${after.seconds} s instead of ${before.seconds} s"
                else -> null
            }
        }
    }
}

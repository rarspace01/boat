package boat.rename

import boat.rename.FileAttributes.videoExtensions
import java.io.File

/**
 * Names a subtitle like the video it belongs to ("Show.S01E01.1080p.en.srt" for "Show.S01E01.1080p.mkv"): players only
 * link the two then. The name of a subtitle often lacks the resolution or codec of the video, or tells another one.
 */
object SubtitlePlacement {

    /** A video at [source] (its path in the release or the library) which is at [target] in the library, or will be. */
    class Video(val source: File, val target: File) {
        internal val key: String? by lazy { DuplicateCleaner.mediaKey(target) }
    }

    /**
     * Where the [subtitle] goes next to its video, [target] is where its own name puts it. Null if none of the [videos] in
     * that folder is of the same movie or episode, or if several are and nothing tells which one it is.
     */
    fun nextToVideo(subtitle: File, target: File, language: String?, videos: Collection<Video>): File? {
        val key = DuplicateCleaner.mediaKey(target) ?: return null
        val suffix = suffixOf(subtitle, language)
        val candidates = videos.filter { it.target.parentFile == target.parentFile && it.key == key }
        // the video of the same release, the one the subtitle is named after, the one of the same resolution and codec
        val nearest = nearest(subtitle, candidates).ifEmpty { candidates }
        val named = namedLike(subtitle, nearest).ifEmpty { nearest }
        val same = named.filter { it.target.nameWithoutExtension + suffix == target.name }.ifEmpty { named }
        return same.distinctBy { it.target.nameWithoutExtension }.singleOrNull()?.let { File(target.parentFile, it.target.nameWithoutExtension + suffix) }
    }

    /**
     * [nextToVideo] for a subtitle of a transfer: the one of a movie which doesn't tell its language ("Subs/2.srt") belongs
     * to the only video of the movie as well.
     */
    fun nextToVideoOfTransfer(subtitle: File, target: File, language: String?, videos: Collection<Video>): File? =
        nextToVideo(subtitle, target, language, videos)
            ?: videos.singleOrNull()?.takeIf {
                language == null && it.target.parentFile == target.parentFile && it.key?.startsWith("movie") == true && !FileAttributes.isMovieExtra(subtitle)
            }?.let { File(target.parentFile, it.target.nameWithoutExtension + suffixOf(subtitle, null)) }

    private fun suffixOf(subtitle: File, language: String?): String =
        (language?.split('.') ?: FileAttributes.flagsOf(subtitle)).joinToString("") { ".$it" } + "." + subtitle.extension

    /** The videos in the folder of the subtitle or the closest one above it ("Show.S01E01/Subs/English.srt"). */
    private fun nearest(subtitle: File, videos: List<Video>): List<Video> {
        val folders = generateSequence(subtitle.parentFile) { it.parentFile }.toList() + listOf(null)
        return videos.filter { it.source.parentFile in folders }.groupBy { folders.indexOf(it.source.parentFile) }.minByOrNull { it.key }?.value.orEmpty()
    }

    private fun namedLike(subtitle: File, videos: List<Video>): List<Video> =
        videos.filter { video ->
            val stem = video.source.nameWithoutExtension
            subtitle.name.startsWith(stem, ignoreCase = true) && subtitle.name.getOrNull(stem.length)?.isLetterOrDigit() != true
        }.groupBy { it.source.nameWithoutExtension.length }.maxByOrNull { it.key }?.value.orEmpty()

    /** The videos which are in the [folder] of the library already. */
    internal fun videosIn(folder: File?): List<Video> =
        folder?.listFiles().orEmpty().filter { it.extension.lowercase() in videoExtensions }.map { Video(it, it) }

    /** The videos of a rename run: those it gave a target, and those which are in the library already. */
    internal class RunVideos {
        private val ofTheRun = HashMap<File, MutableList<Video>>()
        private val inTheLibrary = HashMap<File, List<Video>>()
        private val handled = HashSet<File>()

        /** The run puts [source] at [target], [plain] is that without a mark of a duplicate. */
        fun add(source: File, plain: File, target: File) {
            ofTheRun.getOrPut(plain.absoluteFile.parentFile) { mutableListOf() }.add(Video(source, plain))
            handled += listOf(source.absoluteFile, target.absoluteFile)
        }

        /** A folder is only listed once, it may be on a mount. */
        fun nextToVideo(subtitle: File, target: File, language: String?): File? {
            val folder = target.absoluteFile.parentFile
            val library = inTheLibrary.getOrPut(folder) { videosIn(folder) }.filter { it.source !in handled }
            return nextToVideo(subtitle, target, language, ofTheRun[folder].orEmpty() + library)
        }
    }
}

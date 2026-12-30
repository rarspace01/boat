package boat.rename

import boat.rename.FileAttributes.languageCode
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
import java.io.File

/**
 * Finds the subtitles which are there more than once for the same video ("Movie.en.srt" and "Movie.eng.srt") and those
 * of a release which is gone while another one of the movie or episode is still there. Which of them fits the video
 * can't be told from the names, so they are only listed. The paths are relative to the library.
 */
object SubtitleDuplicates {

    /**
     * What a subtitle is besides the video it belongs to. [tags] are the language, as a two letter code, and everything
     * else behind the name of the video ("forced", "sdh"). A picture subtitle doesn't replace one with text.
     */
    data class Variant(val tags: Set<String>, val isPicture: Boolean)

    /** The [subtitles] of [video] which are the same [variant]. */
    data class Duplicate(val video: String, val variant: Variant, val subtitles: List<String>)

    /**
     * A subtitle not named like a video next to it, [sameAs] is one of the same variant which is named like a video,
     * [others] are the further ones: the files of a variant may say different things. [video] is the only video of the
     * movie or episode, null if there are several and it isn't known which one the subtitle would be for.
     */
    data class Leftover(val subtitle: String, val sameAs: String?, val others: List<String> = emptyList(), val video: String? = null) {
        /** The path next to the [video] under which the players show the subtitle, null if its language isn't known. */
        val renameTo: String?
            get() {
                val tags = endTags(nameOf(subtitle))
                // a picture subtitle (idx, sub) has its languages in the file
                if (video == null || (tags.isEmpty() && extensionOf(subtitle) !in pictureExtensions)) return null
                return (listOf(video.substringBeforeLast('.')) + tags + extensionOf(subtitle)).joinToString(".")
            }
    }

    data class Result(val duplicates: List<Duplicate>, val leftovers: List<Leftover>) {
        /** Without the subtitles which are gone since, a subtitle which is the only one left is no duplicate anymore. */
        fun stillThere(exists: (String) -> Boolean): Result = Result(
            duplicates.map { it.copy(subtitles = it.subtitles.filter(exists)) }.filter { isMoreThanOne(it.subtitles) },
            leftovers.filter { exists(it.subtitle) }.map { leftover ->
                val named = (listOfNotNull(leftover.sameAs) + leftover.others).filter(exists)
                leftover.copy(
                    sameAs = named.firstOrNull(), others = named.drop(1),
                    video = leftover.video?.takeIf { exists(it) && leftover.renameTo?.let(exists) != true },
                )
            },
        )
    }

    private val pictureExtensions = setOf("sub", "idx", "sup")
    private val subtitleFolderNames = setOf("subs", "sub", "subtitles", "subtitle")

    private fun folderOf(path: String) = path.substringBeforeLast('/', "")
    private fun nameOf(path: String) = path.substringAfterLast('/')
    private fun extensionOf(path: String) = nameOf(path).substringAfterLast('.', "").lowercase()

    private fun languageOf(tag: String): String? = languageCode(tag) ?: languageNames[tag]

    private fun tagsOf(rest: String): List<String> =
        rest.substringBeforeLast('.', "").lowercase().split('.').filter { it.isNotEmpty() }

    /**
     * The variant of a subtitle by the [rest] of its name behind the name of its video (".eng.forced.srt"), null if it
     * doesn't say the language: two of those may be in different languages.
     */
    internal fun variantOf(rest: String): Variant? {
        val tags = tagsOf(rest)
        if (tags.none { languageOf(it) != null }) return null
        return Variant(tags.map { languageOf(it) ?: it }.toSet(), extensionOf(rest) in pictureExtensions)
    }

    /** The variant of a subtitle without a video of its name, from the language and flags at the end of the name. */
    private fun variantByEnd(name: String): Variant? = variantOf("." + endTags(name).joinToString(".") + "." + extensionOf(name))

    /** The language and flags at the end of the name. */
    private fun endTags(name: String): List<String> =
        name.substringBeforeLast('.').split('.').drop(1).takeLastWhile { it.lowercase().let { tag -> languageOf(tag) != null || tag in subtitleFlags } }

    /** ".en.srt" of "Movie.en.srt" for "Movie", null if the name goes on with something else, e.g. a resolution or ".dup1". */
    private fun restBehind(videoStem: String, name: String): String? {
        if (!name.startsWith("$videoStem.", ignoreCase = true)) return null
        val rest = name.drop(videoStem.length)
        val first = tagsOf(rest).firstOrNull() ?: return rest
        return rest.takeIf { languageOf(first) != null || first in subtitleFlags }
    }

    /** The two files of a VobSub subtitle (idx and sub) are one. */
    private fun subtitleOf(path: String) = if (extensionOf(path) in setOf("idx", "sub")) path.substringBeforeLast('.') else path

    private fun isMoreThanOne(paths: List<String>) = paths.distinctBy(::subtitleOf).size > 1

    /** The subtitles of [files] which are named like a video next to them, with that video. */
    fun videosOf(files: List<String>): Map<String, String> = matches(files).mapValues { (_, match) -> match.first }

    /** The subtitles named like a video next to them, with the video and what follows its name (".en.srt"). */
    private fun matches(files: List<String>): Map<String, Pair<String, String>> {
        val videosByFolder = files.filter { extensionOf(it) in videoExtensions }.groupBy { folderOf(it) }
        return files.filter { extensionOf(it) in subtitleExtensions }.mapNotNull { path ->
            val folder = folderOf(path)
            // the subtitles of a "Subs" folder belong to the videos next to it
            val candidates = videosByFolder[folder].orEmpty() +
                    (if (nameOf(folder).lowercase() in subtitleFolderNames) videosByFolder[folderOf(folder)].orEmpty() else emptyList())
            candidates
                .mapNotNull { video -> restBehind(nameOf(video).substringBeforeLast('.'), nameOf(path))?.let { video to it } }
                .minByOrNull { (_, rest) -> rest.length }
                ?.let { path to it }
        }.toMap()
    }

    fun find(files: List<String>): Result {
        val videos = files.filter { extensionOf(it) in videoExtensions }
        val keyOfVideo = videos.associateWith { DuplicateCleaner.mediaKey(File(it)) }
        val videosByKey = videos.groupBy { keyOfVideo[it] }

        class Named(val path: String, val video: String, val variant: Variant?)

        val matches = matches(files)
        val named = matches.map { (path, match) -> Named(path, match.first, variantOf(match.second)) }
        val others = files.filter { extensionOf(it) in subtitleExtensions && it !in matches }

        val duplicates = named.filter { it.variant != null }.groupBy { it.video to it.variant!! }
            .filterValues { group -> isMoreThanOne(group.map { it.path }) }
            .map { (key, group) -> Duplicate(key.first, key.second, group.map { it.path }.sorted()) }
            .sortedBy { it.video.lowercase() }

        val namedByKey = named.groupBy { keyOfVideo[it.video] }
        val leftovers = others.mapNotNull { path ->
            val key = DuplicateCleaner.mediaKey(File(path))?.takeIf { it in videosByKey } ?: return@mapNotNull null
            val variant = variantByEnd(nameOf(path))
            // sorted: the order of the files is that of the file system
            val same = variant?.let { namedByKey[key].orEmpty().filter { it.variant == variant }.map { it.path }.sorted() }.orEmpty()
            Leftover(path, same.firstOrNull(), same.drop(1), videosByKey.getValue(key).singleOrNull())
        }.sortedBy { it.subtitle.lowercase() }
        return Result(duplicates, leftovers)
    }
}

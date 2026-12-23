package boat.rename

import boat.rename.FileAttributes.languageCodes
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions

/**
 * Finds the subtitles of a library whose movie or episode isn't there anymore, e.g. after the video was deleted. The
 * paths are relative to the library, the subtitle of another release of a video which is still there is no orphan.
 */
object OrphanSubtitles {

    /** An orphan is [certain] if it has a library name or an episode, so it is known which video is missing. */
    data class Orphan(val path: String, val certain: Boolean)

    private val episodePattern = "(?i)(?<![a-z0-9])s(\\d{1,3})[ ._-]?e(\\d{1,4})(?![0-9])".toRegex()
    private val movieKeyPattern = "^(.*?\\{(?:tmdb|tvdb)-[0-9]+})".toRegex(RegexOption.IGNORE_CASE)
    internal val subtitleFolderNames = setOf("subs", "sub", "subtitles", "subtitle")
    private val titleEndPattern = "(?i)[\\s._(\\[-]*(?:(?:19|20)[0-9]{2}|s[0-9]{1,3}[ ._-]?e[0-9]{1,4})(?![0-9]).*$".toRegex()
    private val nonAlphanumeric = "[^a-z0-9]".toRegex()

    private fun extensionOf(path: String) = path.substringAfterLast('.', "").lowercase()
    private fun folderOf(path: String) = path.substringBeforeLast('/', "")
    private fun nameOf(path: String) = path.substringAfterLast('/')
    private fun normalize(text: String) = text.lowercase().replace(nonAlphanumeric, "")

    /** The name without extension, and without its language and flags: "Movie.en.forced.srt" is "Movie.en.forced", "Movie.en" and "Movie". */
    internal fun stems(name: String): List<String> {
        val stems = mutableListOf(name.substringBeforeLast('.'))
        var parts = stems.first().split('.')
        while (parts.size > 1 && parts.last().lowercase().let { it in languageCodes || it in setOf("forced", "sdh", "cc") }) {
            parts = parts.dropLast(1)
            stems += parts.joinToString(".")
        }
        return stems
    }

    private fun episodeOf(name: String): Pair<Int, Int>? =
        episodePattern.find(name)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    /** The folders of a series: "Series-Shows/S/Some Show". */
    private fun showOf(path: String): String = path.split('/').take(3).joinToString("/")

    fun find(files: List<String>): List<Orphan> {
        val videosByFolder = files.filter { extensionOf(it) in videoExtensions }.groupBy { folderOf(it) }
            .mapValues { (_, videos) -> videos.map { nameOf(it) } }
        val episodesByShow = files.filter { extensionOf(it) in videoExtensions }
            .groupBy({ showOf(it) }, { episodeOf(nameOf(it)) })
            .mapValues { (_, episodes) -> episodes.filterNotNull().toSet() }

        return files.filter { extensionOf(it) in subtitleExtensions }.mapNotNull { subtitle ->
            val folder = folderOf(subtitle)
            val name = nameOf(subtitle)
            // the subtitles of a "Subs" folder belong to the videos next to it
            val videos = videosByFolder[folder].orEmpty() +
                    (if (folder.substringAfterLast('/').lowercase() in subtitleFolderNames) videosByFolder[folderOf(folder)].orEmpty() else emptyList())
            val videoStems = videos.map { it.substringBeforeLast('.').lowercase() }.toSet()
            val episode = episodeOf(name)
            val movieKey = movieKeyPattern.find(name)?.groupValues?.get(1)?.lowercase()
            when {
                stems(name).any { it.lowercase() in videoStems } -> null
                episode != null && subtitle.startsWith("Series-Shows/") -> {
                    val episodes = episodesByShow[showOf(subtitle)].orEmpty()
                    // a show whose videos have no episode numbers in their name can't tell
                    if (episode in episodes) null else Orphan(subtitle, certain = episodes.isNotEmpty())
                }
                movieKey != null -> if (videos.any { it.lowercase().startsWith(movieKey) }) null else Orphan(subtitle, certain = true)
                else -> {
                    val title = normalize(name.substringBeforeLast('.').replace(titleEndPattern, "").replace("^[0-9]+".toRegex(), ""))
                    if (title.isNotEmpty() && videos.any { normalize(it).contains(title) }) null else Orphan(subtitle, certain = false)
                }
            }
        }.sortedBy { it.path.lowercase() }
    }
}

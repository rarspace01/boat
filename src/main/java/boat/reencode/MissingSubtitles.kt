package boat.reencode

import boat.rename.FileAttributes
import boat.rename.OrphanSubtitles
import java.util.Locale

/**
 * The videos without subtitles, from what the re-encode analysis read ([ReencodeAnalysisService]): the subtitle tracks
 * in the file (ffprobe) and the subtitle files next to it which Plex and VLC take for it, of the same name ("Video.mkv"
 * and "Video.en.srt", also in a "Subs" folder next to it). Forced subtitles, only shown where the speech is in another
 * language, don't count.
 */
object MissingSubtitles {

    /** A subtitle of a video, in the file or next to it. [language] is a two letter code ("en") if it is known. */
    data class Subtitle(val language: String?, val forced: Boolean, val external: Boolean)

    /** A video and its subtitles, [subtitles] null if ffprobe couldn't read it and there is no subtitle file either. */
    data class Video(val relativePath: String, val subtitles: List<Subtitle>?)

    /** The videos of a show (or a movie) without subtitles, see [ReencodeEstimate.groups] for the groups. */
    data class Group(
        val path: String,
        /** The folder of the files in the library, the letter folder for a movie which is directly in it. */
        val folder: String,
        val videos: Int,
        /** The videos without subtitles (in the language asked for), by their path below the library root. */
        val missing: List<String>,
        /** The videos which couldn't be read and have no subtitle file: it isn't known if they have subtitles. */
        val unknown: List<String>,
    ) {
        val category: String get() = path.substringBefore('/')
        val name: String get() = path.substringAfterLast('/')
    }

    private val subtitleFolderNames = setOf("subs", "sub", "subtitles", "subtitle")

    /** "en" for "eng", "en" and "EN", null for anything which isn't a language code. */
    fun language(code: String?): String? = FileAttributes.languageCode(code)

    /** "English" for "en", the code itself if Java doesn't know a name for it. */
    fun languageName(code: String): String = Locale.of(code).getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() && it != code } ?: code

    private fun folderOf(path: String) = path.substringBeforeLast('/', "")
    private fun nameOf(path: String) = path.substringAfterLast('/')

    /** The folder of the video a subtitle goes with: its own, or the one above a "Subs" folder. */
    private fun videoFolderOf(subtitle: String): String {
        val folder = folderOf(subtitle)
        return if (nameOf(folder).lowercase() in subtitleFolderNames) folderOf(folder) else folder
    }

    /**
     * Those of the [subtitleFiles] which go with one of the [files] but have no language in their name ("Video.srt",
     * "Video.sdh.srt"), each with a function which gives its path with a language ("Video.en.sdh.srt").
     */
    fun withoutLanguage(files: Collection<AnalysedFile>, subtitleFiles: Collection<String>): Map<String, (String) -> String> {
        val stemsByFolder = files.groupBy({ folderOf(it.relativePath) }, { nameOf(it.relativePath).substringBeforeLast('.').lowercase() })
        return subtitleFiles.mapNotNull { path ->
            val name = nameOf(path)
            val stem = stemsByFolder[videoFolderOf(path)].orEmpty().toSet().let { videos -> OrphanSubtitles.stems(name).firstOrNull { it.lowercase() in videos } }
            if (stem == null || external(name, stem)?.language != null) return@mapNotNull null
            path to { language: String -> path.removeSuffix(name) + stem + "." + language + name.drop(stem.length) }
        }.toMap()
    }

    /** The [files] which were read with the subtitle files of the library ([subtitleFiles]) which go with them. */
    fun videos(files: Collection<AnalysedFile>, subtitleFiles: Collection<String>): List<Video> {
        val subtitlesByFolder = subtitleFiles.groupBy(::videoFolderOf)
        return files.map { file ->
            val stem = nameOf(file.relativePath).substringBeforeLast('.')
            val external = subtitlesByFolder[folderOf(file.relativePath)].orEmpty().mapNotNull { external(nameOf(it), stem) }
            val inside = file.streams?.subtitles?.map { Subtitle(language(it.language), it.forced, external = false) }
            Video(file.relativePath, if (inside == null && external.isEmpty()) null else inside.orEmpty() + external)
        }
    }

    /** The subtitle file [name] if it belongs to the video [videoStem]: "Video.en.forced.srt" for "Video". */
    private fun external(name: String, videoStem: String): Subtitle? {
        val stems = OrphanSubtitles.stems(name)
        val match = stems.firstOrNull { it.equals(videoStem, ignoreCase = true) } ?: return null
        val tags = stems.first().drop(match.length).split('.').map { it.lowercase() }.filter { it.isNotEmpty() }
        return Subtitle(tags.firstNotNullOfOrNull { language(it) }, forced = "forced" in tags, external = true)
    }

    /**
     * True if [video] has no subtitles (in [language], a two letter code, null for any language), null if that isn't
     * known. A subtitle of an unknown language counts for any language: it can't be told, and it is mostly the one which
     * the video was released with.
     */
    fun lacks(video: Video, language: String?): Boolean? {
        val subtitles = video.subtitles?.filter { !it.forced } ?: return null
        return subtitles.none { language == null || it.language == null || it.language == language }
    }

    /** The groups with a video without subtitles (or one which isn't known), the ones with most of them first. */
    fun groups(videos: Collection<Video>, language: String?): List<Group> =
        videos.groupBy { ReencodeEstimate.groupPath(it.relativePath) }.map { (path, groupVideos) ->
            Group(
                path = path,
                folder = ReencodeEstimate.groupFolder(groupVideos.first().relativePath),
                videos = groupVideos.size,
                missing = groupVideos.filter { lacks(it, language) == true }.map { it.relativePath },
                unknown = groupVideos.filter { lacks(it, language) == null }.map { it.relativePath },
            )
        }.filter { it.missing.isNotEmpty() || it.unknown.isNotEmpty() }
            .sortedWith(compareByDescending<Group> { it.missing.size }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.path })

    /** The languages of the subtitles of [videos], the one most videos have first. */
    fun languages(videos: Collection<Video>): List<String> =
        videos.flatMap { video -> video.subtitles.orEmpty().filter { !it.forced }.mapNotNull { it.language }.distinct() }
            .groupingBy { it }.eachCount().entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
}

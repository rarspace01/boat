package boat.rename

import boat.library.LibraryLayout
import boat.releases.DubbedVersion
import boat.releases.TorrentType
import boat.media.MediaItem
import boat.media.MediaType
import boat.rename.EpisodeParser.isOpeningEndingOrOva
import boat.rename.FileAttributes.decodeIfEncoded
import boat.rename.FileAttributes.extractCodec
import boat.rename.FileAttributes.extractResolution
import boat.rename.FileAttributes.isMovieExtra
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.subtitleLanguage
import boat.rename.LibraryFolders.extraNameInFeaturettes
import java.io.File

/**
 * Where a file goes in the library: the folder structure and the new file name.
 */
object LibraryPaths {
    // the folder of a show Plex lists as featurettes
    const val featurettesFolder = "Featurettes"

    // double episodes like "Lecu.S04E13E14 'There's No Pecer Lugu Hzul - Part 2'", not "S04E05-1960s.Week"
    val doubleEpisodePattern = "(?i)(?<![a-z0-9])S[0-9]{1,2}[\\s._-]?E([0-9]{1,4})(?:-?E|-)([0-9]{1,4})(?![0-9a-z])".toRegex()

    // segments of an episode like "Kad Pelafedo - S02 E06b - Apuziperot In Ripoz-Solusod"
    val episodePartPattern = "(?i)(?<![a-z0-9])S[0-9]{1,2}[\\s._-]?E[0-9]{1,4}([a-z])(?![a-z0-9])".toRegex()

    // openings, endings and OVAs go to the extras of the show, OP and ED only in upper case, they're words otherwise ("Ed, Eti n Enav")
    // the folder of a show Plex lists as "Other" extras
    const val otherExtrasFolder = "Other"

    val moviePartPattern = "(?i)(?<=^|[\\s._\\-\\[(])(?:cd|disc|disk|part|pt)[\\s._\\-]?([0-9]{1,2})(?=$|[\\s._\\-\\])])".toRegex()

    /**
     * The part of a movie a file name tells ("cd2", "part 1"), null for the whole movie. A marker which is part of the
     * title of the movie is none: "Part 2" in "Nuk Bogabo - Part 2" is the title, not the second file of it.
     */
    fun moviePartOf(fileName: String, movieTitle: String): Int? {
        fun marker(match: MatchResult) = match.value.lowercase().filter { it.isLetter() } to match.groupValues[1].toInt()
        val titleMarkers = moviePartPattern.findAll(movieTitle).map(::marker).toSet()
        return moviePartPattern.findAll(fileName).map(::marker).firstOrNull { it !in titleMarkers }?.second
    }

    val invalidFileCharsPattern = Regex("[\\\\/:*?\"<>|]")

    fun getTargetFile(
        file: File,
        mediaResult: MediaItem,
        extractedName: String,
        season: Int?,
        episode: Int?,
        /** The library, `RCLONEDIR` of the installation. */
        basePath: String,
        /** The language of a subtitle if it is known already, e.g. told by its text; else only its path is asked. */
        knownLanguage: String? = null,
    ): String {
        val base = basePath
        val idPart = if (!mediaResult.id.isNullOrBlank()) " ${mediaResult.id}" else ""
        if (mediaResult.type == MediaType.Movie) {
            return getMovieTargetFile(file, mediaResult, base, idPart, knownLanguage)
        }
        val firstPart = base + "/" + typeOf(mediaResult).type +
                "/" + LibraryLayout.letterOf(getSafeTitle(mediaResult)) + "/${getSafeTitle(mediaResult)}$idPart"
        if (isOpeningEndingOrOva(file)) {
            return "$firstPart/$otherExtrasFolder/${file.name}"
        }
        extraNameInFeaturettes(file)?.let { return "$firstPart/$featurettesFolder/$it" }
        val optionalSeasonFolder = if(season != null){
            "/Season $season"
        } else {
            ""
        }
        val optionalFileNaming = if(episode != null){
            val seasonStr = String.format("%02d", season ?: 1)
            val episodeStr = String.format("%02d", episode)
            val resolution = extractResolution(file)
            val codec = extractCodec(file)
            val extraInfo = listOfNotNull(resolution, codec).joinToString(".")
            val extraSuffix = if (extraInfo.isNotEmpty()) ".$extraInfo" else ""
            // subtitles of several languages for the same episode
            val languageSuffix = if (file.extension.lowercase() in subtitleExtensions) (knownLanguage ?: subtitleLanguage(file, isEpisode = true, content = null))?.let { ".$it" } ?: "" else ""
            val partSuffix = episodePartPattern.find(decodeIfEncoded(file.nameWithoutExtension))?.groupValues?.get(1)?.lowercase()
                ?: doubleEpisodePattern.find(decodeIfEncoded(file.nameWithoutExtension))
                    ?.takeIf { it.groupValues[1].toInt() == episode && it.groupValues[2].toInt() == episode + 1 }
                    ?.let { "-E" + String.format("%02d", episode + 1) }
                ?: ""
            // a title like "hak5" in "Hak5 {tvdb-79008}" counts as junk, the name must not start with a dot
            val episodeTitle = withoutYearOfShow(extractedName.ifBlank { getSafeTitle(mediaResult) }, getSafeTitle(mediaResult))
            "/${episodeTitle}.S${seasonStr}E${episodeStr}$partSuffix$extraSuffix${dubbedSuffix(file)}$languageSuffix"
        } else if (season != null || mediaResult.type == MediaType.Series) {
            "/${file.nameWithoutExtension}"
        } else {
            ""
        }
        val fileExtension = file.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ""
        return firstPart + optionalSeasonFolder+optionalFileNaming+fileExtension
    }

    /**
     * Movies are stored flat in their letter folder as "Title (Year) {id}.resolution.codec.ext", a dubbed version
     * with its mark in front of the extension ([DubbedVersion]). Subtitles with a
     * language code follow the movie name, extras/samples keep their original name so they don't overwrite the movie.
     */
    private fun getMovieTargetFile(file: File, mediaResult: MediaItem, base: String, idPart: String, knownLanguage: String?): String {
        val safeTitle = getSafeTitle(mediaResult)
        val folder = base + "/" + typeOf(mediaResult).type + "/" + LibraryLayout.letterOf(safeTitle)
        val extension = file.extension.lowercase()
        val isSubtitle = extension in subtitleExtensions
        val subtitleLanguage = if (isSubtitle) knownLanguage ?: subtitleLanguage(file, isEpisode = false, content = null) else null
        if (isMovieExtra(file, mediaResult.title) || (isSubtitle && subtitleLanguage == null)) {
            return "$folder/${file.name}"
        }
        val yearPart = mediaResult.year?.let { " ($it)" } ?: ""
        val mediaInfo = listOfNotNull(extractResolution(file), extractCodec(file))
        val mediaInfoSuffix = if (mediaInfo.isNotEmpty()) "." + mediaInfo.joinToString(".") else ""
        val partSuffix = moviePartOf(file.nameWithoutExtension, mediaResult.title)?.let { " - pt$it" } ?: ""
        val languageSuffix = subtitleLanguage?.let { ".$it" } ?: ""
        val fileExtension = if (file.extension.isNotEmpty()) ".${file.extension}" else ""
        return "$folder/$safeTitle$yearPart$idPart$mediaInfoSuffix$partSuffix${dubbedSuffix(file)}$languageSuffix$fileExtension"
    }

    /** A dubbed version stays marked, and its subtitles with it, see [DubbedVersion]. */
    private fun dubbedSuffix(file: File): String = DubbedVersion.markOf(DubbedVersion.languageOf(file.name))

    private val yearBehindTitlePattern = "[\\s._-]*(\\((?:19|20)\\d{2}\\))[\\s._-]*$".toRegex()

    /**
     * The [title] of an episode without the year in parentheses behind it if the [showTitle], the name of the folder of
     * the show, has the same one: TVDB names some shows "Bogabo (2021)", the episodes in that folder are just "Bogabo".
     * Another year stays, it tells another show.
     */
    fun withoutYearOfShow(title: String, showTitle: String): String {
        val year = yearBehindTitlePattern.find(title) ?: return title
        val yearOfShow = yearBehindTitlePattern.find(showTitle) ?: return title
        return if (year.groupValues[1] == yearOfShow.groupValues[1]) title.substring(0, year.range.first).ifBlank { title } else title
    }

    fun getSafeTitle(mediaResult: MediaItem): String {
        return getSafeTitle(mediaResult.title)
    }

    fun getSafeTitle(title: String): String {
        // a leading dot like in ".hack//G.U. Trilogy" would make a hidden file, the apostrophe is not part of a name in the library
        return title.replace("//", " ").replace(invalidFileCharsPattern, "").replace("'", "").trimStart('.', ' ')
    }

    /**
     * A name from a torrent or hoster as one file or folder name: no separators, no `..` and no leading dot, so it
     * can't point anywhere else in the remote.
     */
    fun getSafeName(name: String, fallback: String = "download"): String =
        getSafeTitle(name.replace('/', ' ').replace('\\', ' ')).trim().ifEmpty { fallback }

    /** A relative path from a torrent ("Folder/Sub/File.mkv") with every part made safe, `.`, `..` and empty parts left out. */
    fun getSafeRelativePath(path: String, fallback: String = "download"): String =
        path.split('/', '\\').filter { it.isNotBlank() && it != "." && it != ".." }.map { getSafeName(it, fallback) }
            .joinToString("/").ifEmpty { fallback }

    /** The type folder of a matched title, "transfer" for anything but a movie or series. */
    private fun typeOf(mediaResult: MediaItem): TorrentType = when (mediaResult.type) {
        MediaType.Movie -> TorrentType.MOVIES
        MediaType.Series -> TorrentType.SERIES_SHOWS
        else -> TorrentType.TRANSFER
    }
}

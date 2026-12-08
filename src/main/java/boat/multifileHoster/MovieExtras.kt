package boat.multifileHoster

import boat.rename.FileAttributes.decodeIfEncoded
import boat.rename.FileAttributes.movieExtraPattern
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
import boat.rename.LibraryPaths.moviePartPattern
import boat.rename.discStructureFolderNames
import boat.torrent.TorrentFile

/**
 * Tells the extras, samples and trailers of a movie torrent, which are not downloaded: movies are stored flat in their
 * letter folder, an extra would end up there on its own.
 */
object MovieExtras {

    // folder names which only mean extras as a whole name, as words of a title they are common
    private val extrasFolderNames = setOf(
        "special features", "specials", "other", "others", "deleted", "shorts", "making of", "outtakes", "bloopers",
        "gag reel", "screens", "screenshots", "proof",
    )

    private val separatorPattern = "[\\s._-]+".toRegex()

    /**
     * The extras among [files], told by their name or any folder above them. The largest video is the movie and never
     * an extra, neither are the folders it is in ("Movie + Extras") nor the subtitles named after it. The other videos
     * of a disc structure (the menus and streams in "BDMV/STREAM") are extras, and so is every other video smaller than
     * [MAX_EXTRA_SHARE] of the movie which is not a part of it ("cd2"), e.g. a numbered stream like "00001.m2ts".
     */
    fun find(files: List<TorrentFile>): Set<TorrentFile> {
        val movie = files.filter { isVideo(it) }.maxByOrNull { it.filesize } ?: return emptySet()
        val moviePath = path(movie)
        val movieName = moviePath.last().substringBeforeLast('.')
        return files.filter { file ->
            file !== movie && (isExtra(path(file), moviePath.dropLast(1), movieName) || isOtherVideoOfTheMovie(file, movie))
        }.toSet()
    }

    private fun isOtherVideoOfTheMovie(file: TorrentFile, movie: TorrentFile): Boolean {
        if (!isVideo(file)) return false
        val path = path(file)
        if (path.dropLast(1).any { it.lowercase() in discStructureFolderNames }) return true
        val isSmall = file.filesize > 0 && file.filesize < movie.filesize * MAX_EXTRA_SHARE
        return isSmall && !moviePartPattern.containsMatchIn(path.last().substringBeforeLast('.'))
    }

    private fun isVideo(file: TorrentFile) = extension(path(file).last()) in videoExtensions

    /** A video smaller than this share of the movie is no version of it: a sample, a menu or a stream of a disc. */
    private const val MAX_EXTRA_SHARE = 0.1

    private fun isExtra(path: List<String>, movieFolders: List<String>, movieName: String): Boolean {
        val folders = path.dropLast(1)
        val sharedFolders = folders.zip(movieFolders).takeWhile { (folder, movieFolder) -> folder == movieFolder }.size
        if (folders.drop(sharedFolders).any(::isExtrasFolder)) return true
        val fileName = path.last()
        if (extension(fileName) in subtitleExtensions && fileName.startsWith("$movieName.")) return false
        return movieExtraPattern.containsMatchIn(fileName.substringBeforeLast('.'))
    }

    private fun isExtrasFolder(name: String) =
        movieExtraPattern.containsMatchIn(name) || name.lowercase().replace(separatorPattern, " ").trim() in extrasFolderNames

    private fun extension(fileName: String) = fileName.substringAfterLast('.', "").lowercase()

    private fun path(file: TorrentFile): List<String> =
        (file.name?.takeIf { it.isNotBlank() } ?: DownloadFileNames.extractFileNameFromUrl(file.url))
            .split('/').filter { it.isNotEmpty() }.map(::decodeIfEncoded).ifEmpty { listOf("") }
}

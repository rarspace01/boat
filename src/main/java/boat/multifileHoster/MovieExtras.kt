package boat.multifileHoster

import boat.rename.FileAttributes.decodeIfEncoded
import boat.rename.FileAttributes.movieExtraPattern
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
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
     * an extra, neither are the folders it is in ("Movie + Extras") nor the subtitles named after it.
     */
    fun find(files: List<TorrentFile>): Set<TorrentFile> {
        val movie = files.filter { extension(path(it).last()) in videoExtensions }.maxByOrNull { it.filesize } ?: return emptySet()
        val moviePath = path(movie)
        val movieName = moviePath.last().substringBeforeLast('.')
        return files.filter { file -> file !== movie && isExtra(path(file), moviePath.dropLast(1), movieName) }.toSet()
    }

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

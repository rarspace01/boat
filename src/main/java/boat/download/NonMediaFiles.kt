package boat.download

import boat.rename.FileAttributes.decodeIfEncoded
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
import boat.core.TorrentFile
import boat.releases.MediaExtensions

/**
 * Tells the files of a series torrent which are no episodes: images, nfo, txt, checksums and the like. Only videos and
 * subtitles are downloaded.
 */
object NonMediaFiles {

    /**
     * The files among [files] which are neither video nor subtitle. A torrent without any video is not filtered at
     * all, there is nothing to tell what is wanted then.
     */
    fun find(files: List<TorrentFile>): Set<TorrentFile> {
        if (files.none { isVideo(it) }) return emptySet()
        return files.filterNot { isVideo(it) || isSubtitle(it) }.toSet()
    }

    /** Whether none of the [files] is a video, see [MediaExtensions.hasNoVideo]. */
    fun hasNoVideo(files: List<TorrentFile>): Boolean = MediaExtensions.hasNoVideo(files.map { nameOf(it) })

    /** The name of the file at the hoster, else the one in its url. */
    fun nameOf(file: TorrentFile): String = file.name?.takeIf { it.isNotBlank() } ?: DownloadFileNames.extractFileNameFromUrl(file.url)

    private fun isVideo(file: TorrentFile) = extension(file) in videoExtensions

    private fun isSubtitle(file: TorrentFile) = extension(file) in subtitleExtensions

    private fun extension(file: TorrentFile): String {
        return decodeIfEncoded(nameOf(file)).substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }
}

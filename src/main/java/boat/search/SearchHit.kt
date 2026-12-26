package boat.search

import boat.releases.DubbedVersion
import boat.releases.MagnetUris
import boat.releases.MediaExtensions
import boat.releases.MediathekLinks
import boat.releases.ReleaseNames
import java.util.Date

/**
 * A release a search engine found. The engine fills in what its site lists, then each stage of the search makes a copy
 * with what it adds: the seeders of the tracker ([statsVerified]), the hosters which have it [cached] and its rating.
 */
data class SearchHit(
    /** The short name of the search engine which found it. */
    val source: String = "NONE",
    val name: String = "",
    val date: Date? = null,
    val size: String = "",
    val sizeInMB: Double = 0.0,
    val seeder: Int = -1,
    val leecher: Int = -1,
    val magnetUri: String = "",
    /** The engine marks the uploader as trusted. */
    val isVerified: Boolean = false,
    /** The [seeder] and [leecher] are from the tracker, not only from the engine. */
    val statsVerified: Boolean = false,
    /** The names of the hosters which have it cached. */
    val cached: List<String> = emptyList(),
    /** The names of the files of the torrent, if a hoster which has it cached listed them, null if unknown. */
    val fileNames: List<String>? = null,
    val searchRating: Double = 0.0,
    /** How the rating came about, as plain text, the search results have it in a comment. */
    val debugRating: String = "",
) {
    /** The btih hash of the magnet uri, null for other uris (e.g. direct download urls). */
    val infoHash: String?
        get() = MagnetUris.infoHash(magnetUri)

    /**
     * Never empty: the info hash, else the uri, else the engine and the name. An empty id would be contained in every
     * uri and so match any transfer. It is the same for every copy of a hit.
     */
    val torrentId: String
        get() = infoHash ?: magnetUri.ifEmpty { null } ?: "hit-$source-$name"

    /** A file of a public broadcaster: always there like a cached torrent, and what its name says. */
    val isFromBroadcaster: Boolean
        get() = MediathekLinks.isVideoFile(magnetUri)

    /** Known not to be in the original language. Only broadcasters tell that, the name of a torrent isn't reliable. */
    val isDubbed: Boolean
        get() = isFromBroadcaster && DubbedVersion.isDubbed(name)

    /** A hoster listed the files of the torrent and none is a video: a fake named like a release. */
    val hasNoVideo: Boolean
        get() = fileNames?.let { MediaExtensions.hasNoVideo(it) } ?: false

    val sizeInBytes: Long
        get() = (sizeInMB * 1024 * 1024).toLong()

    /** The [name], or the one in the uri if the engine listed none (or the uri as name). */
    val releaseName: String
        get() = ReleaseNames.extractTorrentName(name, magnetUri)

    /** Two hits of the same torrent are the same, whichever engine found them. */
    override fun equals(other: Any?): Boolean = other is SearchHit && torrentId == other.torrentId

    override fun hashCode(): Int = torrentId.hashCode()

    /** For the logs, plain text. The search results show it as html (`boat.web.searchHitEntry`). */
    override fun toString(): String =
        "SearchHit[$name, $source" + (if (size.isNotEmpty()) ", $size" else "") + (if (seeder >= 0) ", S/L $seeder/$leecher" else "") +
            (if (cached.isNotEmpty()) ", cached at $cached" else "") + "]"

    companion object {
        /** A download link the user gave or picked, without anything a search would know but its size (0 if unknown). */
        fun of(uri: String, sizeInBytes: Long = 0): SearchHit =
            SearchHit(source = "🖥", magnetUri = uri, sizeInMB = sizeInBytes.coerceAtLeast(0) / 1024.0 / 1024.0)
    }
}

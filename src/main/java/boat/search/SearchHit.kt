package boat.search

import boat.releases.MagnetUris
import boat.releases.ReleaseNames
import java.util.Date

/**
 * A release a search engine found. The engine fills in what its site lists, then the search adds the seeders of the
 * tracker ([statsVerified]), the hosters which have it [cached] and its rating.
 */
data class SearchHit(
    /** The short name of the search engine which found it. */
    var source: String = "NONE",
    var name: String = "",
    var date: Date? = null,
    var size: String = "",
    var sizeInMB: Double = 0.0,
    var seeder: Int = -1,
    var leecher: Int = -1,
    var magnetUri: String = "",
    /** The engine marks the uploader as trusted. */
    var isVerified: Boolean = false,
    /** The [seeder] and [leecher] are from the tracker, not only from the engine. */
    var statsVerified: Boolean = false,
    /** The names of the hosters which have it cached. */
    var cached: MutableList<String> = mutableListOf(),
    var searchRating: Double = 0.0,
    /** How the rating came about, as plain text, the search results have it in a comment. */
    var debugRating: String = "",
) {
    /** The btih hash of the magnet uri, null for other uris (e.g. direct download urls). */
    val infoHash: String?
        get() = MagnetUris.infoHash(magnetUri)

    /**
     * Never empty: the info hash, else the uri, else an id of this instance. An empty id would be contained in every
     * uri and so match any transfer.
     */
    val torrentId: String
        get() = infoHash ?: magnetUri.ifEmpty { null } ?: "hit-" + System.identityHashCode(this)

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
        /** A download link the user gave, without anything a search would know. */
        fun of(uri: String): SearchHit = SearchHit(source = "🖥", magnetUri = uri)
    }
}
